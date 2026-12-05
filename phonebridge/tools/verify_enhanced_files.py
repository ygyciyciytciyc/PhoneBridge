"""Exercise the production file endpoint with disposable pairing on the two USB-attached phones."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import contextlib
import hashlib
import json
from pathlib import Path
import secrets
import ssl
import subprocess as sp
import sys
import tempfile
import threading
import time
import uuid

from cryptography import x509
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from galaxy_usb import usb_serial

backend=Path(__file__).resolve().parents[1]/"backend"/"wifi"
sys.path.insert(0,str(backend))
from enhanced_files import Hub, Server, Handler, access_key, encode
from receive_share import receiving_folder


def adb(serial,*args,**kwargs):
    return sp.run(["adb","-s",serial,*args],check=True,capture_output=True,**kwargs)


def test(serial,package,mode):
    result=adb(serial,"shell","am","instrument","-w","-r","-e","class",
               "dev.localworkbench.phonebridge.share.EnhancedFilesDeviceTest#pairedEndpoint","-e","enhancedTest",mode,
               package+".test/androidx.test.runner.AndroidJUnitRunner",text=True,timeout=185)
    if "OK (1 test)" not in result.stdout:
        raise RuntimeError(result.stdout[:2600])
    print(f"{mode} on {package} passed",flush=True)

def installed(serial,address,queued=False):
    if serial!=usb_serial():raise ValueError("Select the paired USB Galaxy S26 Ultra")
    pkg="dev.localworkbench.phonebridge"
    name="PB-installed-"+uuid.uuid4().hex[:12]+".bin"
    downloads=Path(sp.check_output(["xdg-user-dir","DOWNLOAD"],text=True).strip())
    path=receiving_folder(downloads/"PhoneBridge",name)/name
    expected=bytes((i*23+7)%256 for i in range(180137))
    assert not path.exists()
    def control(op,args=None):
        response=json.loads(sp.check_output(["companionctl",op,json.dumps(args or {})],text=True))
        return response.get("result",response)
    queue_id=None
    state=control("files.status")
    if state["phase"] in ("Sending","Receiving","Preparing"):raise ValueError("Finish the current desktop transfer first")
    try:
        control("files.engine.set",{"engine":"enhanced"})
        with ThreadPoolExecutor() as threads:
            phone=threads.submit(adb,serial,"shell","am","instrument","-w","-e","class",
                "dev.localworkbench.phonebridge.share.EnhancedFilesDeviceTest#installedDesktop",
                "-e","installedDesktop",address,"-e","fixtureName",name,"-e","queuedWired","yes" if queued else "no",
                pkg+".test/androidx.test.runner.AndroidJUnitRunner",text=True,timeout=125)
            deadline=time.monotonic()+60
            while not path.exists() or control("files.status")["phase"]!="Received":
                if phone.done():raise RuntimeError(phone.result().stdout[-1700:])
                if time.monotonic()>deadline:raise TimeoutError("The installed desktop did not receive the generated file")
                time.sleep(.2)
            assert path.read_bytes()==expected
            peers=control("files.status")["phones"]
            if len(peers)!=1:raise RuntimeError("The installed round trip requires exactly one available test handset")
            if queued:
                result=control("files.queue.add",{"paths":[str(path)],"phone":peers[0]["id"],"priority":"high",
                    "timing":"at","at":int(time.time()*1000)+4000})
                assert result["ok"],result
                queue_id=result["id"]
                assert any(r["id"]==queue_id and not r.get("started") for r in control("files.status")["queue"])
            else:
                assert control("files.send",{"urls":[path.as_uri()],"phone":peers[0]["id"]})["ok"]
            result=phone.result()
            if "OK (1 test)" not in result.stdout:raise RuntimeError(result.stdout[-1900:])
            if queued:
                assert not any(r["id"]==queue_id for r in control("files.status")["queue"])
                print("Verified phone and desktop queues over the selected wired interface",flush=True)
            print("Installed desktop and paired S26 verified both directions through the app UI. SHA-256 "+hashlib.sha256(expected).hexdigest())
    finally:
        if queue_id and any(r["id"]==queue_id for r in control("files.status")["queue"]):control("files.queue.cancel",{"id":queue_id})
        if path.is_file() and path.read_bytes()==expected:path.unlink()
        if state["engine"]!="enhanced":control("files.engine.set",{"engine":state["engine"]})

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("receiver",help="USB serial of the S24 FE, or the S26 Ultra for --installed")
    parser.add_argument("address",help="This PC's reachable local IPv4 address")
    parser.add_argument("--usb-port",help="Also exercise accessory mode on this explicitly selected S24 FE port")
    parser.add_argument("--cable-only",action="store_true",help="Run just the authorized USB accessory check")
    parser.add_argument("--tether-peer",help="Test both directions on the S24 only, requiring its tether interface IP as the source")
    parser.add_argument("--installed",action="store_true",help="Verify a round trip through the S26 UI and the installed, paired desktop")
    parser.add_argument("--queued-wired",action="store_true",help="Verify both queues over the Galaxy’s selected wired route")
    args=parser.parse_args()
    if args.queued_wired and not args.installed:parser.error("--queued-wired requires --installed")
    if args.installed:
        if args.cable_only or args.usb_port or args.tether_peer:parser.error("--installed verifies the LAN route")
        installed(args.receiver,args.address,args.queued_wired)
        return
    if args.cable_only and not args.usb_port:parser.error("--cable-only requires --usb-port")
    if args.tether_peer and args.usb_port:parser.error("Test tethering and accessory mode separately")
    sender=None if args.cable_only or args.tether_peer else usb_serial()
    devices=sp.check_output(["adb","devices","-l"],text=True)
    s24=next((line for line in devices.splitlines() if line.startswith(args.receiver+" ") and
              "usb:" in line and "model:SM_S721B" in line),None)
    if not s24:raise ValueError("Select the USB Galaxy S24 FE")
    if args.usb_port and f"usb:{args.usb_port} " not in s24:raise ValueError("USB port must match the selected S24 FE")
    target=args.receiver
    packages=["dev.localworkbench.phonebridge","dev.localworkbench.phonebridge.share"]
    with tempfile.TemporaryDirectory(prefix="phonebridge-enhanced-test-") as tmp, contextlib.ExitStack() as stack:
        root=Path(tmp)
        sp.run(["openssl","req","-new","-x509","-noenc","-newkey","ec","-pkeyopt","ec_paramgen_curve:prime256v1",
                "-sha256","-days","1","-subj","/CN=PhoneBridge file fixture","-keyout",str(root/"key"),"-out",str(root/"cert")],
               check=True,capture_output=True)
        cert=x509.load_pem_x509_certificate((root/"cert").read_bytes())
        pin=encode(hashlib.sha256(cert.public_key().public_bytes(Encoding.DER,PublicFormat.SubjectPublicKeyInfo)).digest())
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(root/"cert",root/"key")
        secret=[encode(secrets.token_bytes(32)) for _ in packages]
        peers={str(i):(f"Fixture phone {i}",access_key(key)) for i,key in enumerate(secret)}
        hub=Hub(root,root/"received",lambda:peers,lambda _:None)
        # Bind just the selected LAN address. The accessory test uses a loopback-only listener.
        label="PB-enhanced-"+uuid.uuid4().hex[:10]
        for i,(serial,pkg) in enumerate(zip((sender,target),packages)):
            if serial is None:continue
            cfg=dict(host=args.address,port=43892,secret=secret[i],pin=pin,prefix=label,target="1")
            # Disposable test credentials travel only over USB stdin to the test's private directory.
            adb(serial,"shell","run-as",pkg,"sh","-c","'cat > cache/enhanced-fixture.json'",input=json.dumps(cfg).encode())
            stack.callback(adb,serial,"shell","run-as",pkg,"rm","-f","cache/enhanced-fixture.json")
        source_ips=set()
        class ObservedHandler(Handler):
            def respond(self, code, size, kind):
                source_ips.add(self.client_address[0])
                super().respond(code,size,kind)
        def verify_upload(suffix=""):
            manifest=hashlib.sha256()
            for i in range(5):
                expected=bytes((j*19+i)%256 for j in range(190000+i*27001))
                received=(root/"received"/f"{label}-{i}{suffix}.bin").read_bytes()
                assert received==expected
                manifest.update(hashlib.sha256(received).digest())
            print("Five source and destination payloads matched. Batch SHA-256 "+manifest.hexdigest(),flush=True)
        start=time.monotonic()
        if not args.cable_only:
            server=stack.enter_context(Server((args.address,43892),hub,tls))
            server.RequestHandlerClass=ObservedHandler
            threading.Thread(target=server.serve_forever,daemon=True).start()
            stack.callback(server.shutdown)
            test(target if args.tether_peer else sender,packages[1] if args.tether_peer else packages[0],"send")
            verify_upload()
            def receive_with(queue):
                with ThreadPoolExecutor() as threads:
                    receiving=threads.submit(test,target,packages[1],"receive")
                    deadline=time.monotonic()+25
                    while "1" not in hub.online:
                        if receiving.done():receiving.result()
                        if time.monotonic()>deadline:raise TimeoutError("Receiving handset did not contact the desktop")
                        time.sleep(.15)
                    queue()
                    receiving.result()
            receive_with(lambda:hub.queue_local("1",sorted((root/"received").iterdir())))
            if args.tether_peer:
                assert source_ips=={args.tether_peer},source_ips
                print("Verified both directions over USB tethering from "+args.tether_peer,flush=True)
            else:
                receive_with(lambda:test(sender,packages[0],"relay"))
                print(f"Desktop-to-phone and phone-to-phone delivery verified in {time.monotonic()-start:.1f}s including instrumentation startup",flush=True)
        if args.usb_port:
            cable=stack.enter_context(Server(("127.0.0.1",43892),hub,tls))
            cable.RequestHandlerClass=ObservedHandler
            threading.Thread(target=cable.serve_forever,daemon=True).start()
            stack.callback(cable.shutdown)
            proc=sp.Popen([sys.executable,"-B",str(backend/"file_accessory.py"),"--usb-port",args.usb_port],stdout=sp.PIPE,text=True)
            def stop_usb():
                proc.terminate()
                final,_=proc.communicate(timeout=6)
                if final:print(final.strip(),flush=True)
            stack.callback(stop_usb)
            line=proc.stdout.readline().strip()
            print(line,flush=True)
            if not line.startswith("USB connected"):raise RuntimeError("Cable connection unavailable")
            adb(target,"wait-for-device",timeout=30)
            test(target,packages[1],"usb-send")
            verify_upload("" if args.cable_only else " (1)")
            sent=[root/"received"/f"{label}-{i}.bin" for i in range(5)]
            hub.queue_local("1",sent)
            test(target,packages[1],"usb-receive")
            print("Return delivery verified on the S24 FE over USB",flush=True)
            test(target,packages[1],"usb-sync")
            [updated]=list((root/"received"/"PhoneBridge Sync"/"1").glob("*/nested/sample.bin"))
            assert updated.read_bytes()==bytes((i*17)%256 for i in range(12671))
            print("Continuous folder sync copied a nested document and its later edit",flush=True)


if __name__=="__main__":
    main()
