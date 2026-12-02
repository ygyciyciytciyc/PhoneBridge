#!/usr/bin/env python3
"""Verify Kotlin↔Linux handoff on unmetered WLAN. Only the initial pinned file socket is forwarded over USB.
This is a compatibility check for when the desktop has no active P2P group. It never switches system radios."""
import argparse, base64, hashlib, hmac, json, os, re, socket, ssl, subprocess as sp, sys, tempfile, time, uuid
from pathlib import Path
from cryptography import x509
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from verify_background_files import usb
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"backend/wifi"))
from file_web import Handoff,active_path
from receive_share import DirectStream,LinkLost,send_upload,save_stream

def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument("--phone",choices=["s26","s24"],default="s26")
    opt=parser.parse_args();sn,pkg=usb()[opt.phone];adb=["adb","-s",sn];prefix="dev.localworkbench.phonebridge.share."
    runner=pkg+".test/androidx.test.runner.AndroidJUnitRunner"
    def instr(name,fields):
        cmd=[*adb,"shell","am","instrument","-w","-r","-e","class",prefix+name]
        for k,v in fields.items():cmd+=["-e",k,v]
        return cmd+[runner]
    route=active_path()
    if not route or route[2]:raise RuntimeError("The PC must start on unmetered Wi-Fi or Ethernet")
    ident=sp.check_output(instr("BackgroundPhoneFileTest#identifySavedPeerForHardwareTest",{"bgIdentity":"yes"}),text=True,timeout=22)
    pin=re.search(r"fixtureTlsPin=([\w-]{43})",ident)[1]
    ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);ctx.check_hostname=False;ctx.verify_mode=ssl.CERT_NONE
    for upload in (True,False):
        role="receive" if upload else "send";fid=str(uuid.uuid4());name="PB-desktop-"+fid+".bin";data=hashlib.sha256(fid.encode()).digest()*2048
        sha=hashlib.sha256(data).hexdigest();meta=dict(name=name,size=len(data),hash=sha,mime="application/octet-stream")
        key=hashlib.sha256(("usb-file-check/"+fid).encode()).digest()
        token=base64.urlsafe_b64encode(hmac.digest(key,("PhoneBridge files v1\ntoken/"+fid).encode(),"sha256")).decode().rstrip("=")
        port=sp.check_output([*adb,"forward","tcp:0","tcp:43891"],text=True).strip();assert port.isdigit()
        proc=sp.Popen(instr("DesktopHandoffTest#physicalInterop",{"desktopFileRole":role,"desktopFileId":fid}),stdout=sp.PIPE,text=True)
        try:
            end=time.monotonic()+14
            while True:
                try:
                    sock=socket.create_connection(("127.0.0.1",int(port)),2)
                    try:conn=ctx.wrap_socket(sock,server_hostname=None);break
                    except BaseException:sock.close();raise
                except (OSError,ssl.SSLError):
                    if time.monotonic()>end or proc.poll() is not None:raise RuntimeError("Phone did not start the Wi-Fi-only test socket: "+(proc.communicate(timeout=10)[0][-1200:] if proc.poll() is not None else "deadline"))
                    time.sleep(.25)
            with tempfile.TemporaryDirectory() as tmp,conn:
                conn.settimeout(48)
                cert=x509.load_der_x509_certificate(conn.getpeercert(binary_form=True))
                actual=base64.urlsafe_b64encode(hashlib.sha256(cert.public_key().public_bytes(Encoding.DER,PublicFormat.SubjectPublicKeyInfo)).digest()).decode().rstrip("=")
                assert hmac.compare_digest(actual,pin)
                root=Path(tmp);src=root/name;src.write_bytes(data);dest=root/"Downloads/PhoneBridge"
                g=dict(version=3,token=token,id=fid,pin=pin);original=active_path()
                def wifi():return original if active_path()==original and not original[2] else None
                def drop():
                    try:conn.shutdown(socket.SHUT_RDWR)
                    except OSError:pass
                h=Handoff(g,upload,drop,"USB-loopback-fixture",route=wifi,inform=lambda _:None)
                with conn.makefile("rwb") as stream:
                    class FirstHalf(DirectStream):
                        left=32768
                        def read(self,n):
                            if upload or not h.armed:return super().read(n)
                            if self.left==0:drop();raise LinkLost("Fixture nearby link ended")
                            b=super().read(min(n,self.left));self.left-=len(b);return b
                    f=FirstHalf(stream);ok=False
                    try:
                        result=send_upload(f,dict(g,localUpload=[str(src)],localFiles=[meta]),None,h) if upload else save_stream(f,dest,g,handoff=h)
                        assert result["reused"]==32768 and result["bytes"]==len(data) and h.method=="Internet P2P · unmetered"
                        if not upload:assert (dest.parent/name).read_bytes()==data
                        ok=True
                    finally:h.close(not ok)
            report=proc.communicate(timeout=12)[0]
            if "OK (1 test)" not in report:raise RuntimeError(report[-2000:])
            print(("Linux → Galaxy" if upload else "Galaxy → Linux")+" local=32768 online=32768 sha256="+sha,flush=True)
        finally:
            sp.run([*adb,"forward","--remove","tcp:"+port],check=True)
            if proc.poll() is None:proc.terminate()
if __name__=="__main__":main()
