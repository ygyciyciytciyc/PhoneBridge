"""Receive a pinned TLS file stream over the call group or a disposable sender-owned group."""
import base64
import hashlib
import getpass
import hmac
import ipaddress
import json
import os
import re
import signal
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from cryptography import x509
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from wifi_p2p import NM, PROFILE, STATE, command as cli, p2p_device

LIMIT=8*1024**3

def nm_profile(g, profile_id):
    from gi.repository import Gio, GLib
    v=GLib.Variant
    settings={"connection":{"id":v("s","PhoneBridge incoming files"),"uuid":v("s",profile_id),"type":v("s","802-11-wireless"),"autoconnect":v("b",False),"permissions":v("as",["user:"+getpass.getuser()+":"])},
              "802-11-wireless":{"ssid":v("ay",g["ssid"].encode()),"mode":v("s","infrastructure"),"hidden":v("b",True)},
              "802-11-wireless-security":{"key-mgmt":v("s","wpa-psk"),"psk":v("s",g["psk"])},
              "ipv4":{"method":v("s","auto"),"never-default":v("b",True),"ignore-auto-dns":v("b",True)},
              "ipv6":{"method":v("s","disabled")}}
    freq = g.get("frequency", 0)
    if type(freq) is int:
        band, channel = ("bg", (freq-2407)//5) if 2412 <= freq <= 2472 else ("a", (freq-5000)//5)
        if (band == "bg" or 5180 <= freq <= 5885) and freq % 5 == (2 if band == "bg" else 0):
            settings["802-11-wireless"].update({"band":v("s",band), "channel":v("u",channel)})
    bus=Gio.bus_get_sync(Gio.BusType.SYSTEM,None)
    bus.call_sync(NM,"/org/freedesktop/NetworkManager/Settings",NM+".Settings","AddConnectionUnsaved",
                  v("(a{sa{sv}})",(settings,)),None,Gio.DBusCallFlags.NONE,12000,None)


def read_exact(stream,n):
    buf=bytearray()
    while len(buf)<n:
        part=stream.read(n-len(buf))
        if not part:raise ValueError("File stream interrupted")
        buf.extend(part)
    return bytes(buf)


def frame(data):
    return struct.pack("!I",len(data))+data


def read_header(stream):
    n=struct.unpack("!I",read_exact(stream,4))[0]
    if not 1<=n<=65536:raise ValueError("Invalid manifest size")
    return read_exact(stream,n)


def safe_name(name):
    if not isinstance(name,str) or not 1<=len(name)<=256:raise ValueError("Invalid filename")
    name=re.sub(r'[\x00-\x1f\x7f<>:"|?*]',"_",name.replace("\\","/").rsplit("/",1)[-1]).strip().strip(".")
    return (name or "Shared file").encode()[:180].decode(errors="ignore")


def save_stream(stream,dest,g):
    stream.write(struct.pack("!I",0x50424631)+frame(g["token"].encode()));stream.flush()
    files=json.loads(read_header(stream))
    if not isinstance(files,list) or not 1<=len(files)<=32:raise ValueError("Invalid file count")
    for item in files:
        if type(item.get("size")) is not int or not 0<=item["size"]<=LIMIT or not re.fullmatch(r"[a-f0-9]{64}",item.get("hash","")):
            raise ValueError("Invalid file metadata")
        safe_name(item["name"])
    total=sum(item["size"] for item in files)
    if total>LIMIT:raise ValueError("Selection exceeds 8 GiB")
    dest.mkdir(mode=0o700,parents=True,exist_ok=True)
    created=[]
    with tempfile.TemporaryDirectory(prefix=".receiving-",dir=dest) as tmp:
        for i,item in enumerate(files):
            remaining=item["size"];sha=hashlib.sha256()
            with (Path(tmp)/str(i)).open("xb") as out:
                while remaining:
                    data=read_exact(stream,min(remaining,128*1024))
                    out.write(data);sha.update(data);remaining-=len(data)
                out.flush();os.fsync(out.fileno())
            if not hmac.compare_digest(sha.hexdigest(),item["hash"]):raise ValueError("File checksum mismatch")
        try:
            for i,item in enumerate(files):
                name=Path(safe_name(item["name"]))
                for index in range(10000):
                    path=dest/(name.name if not index else f"{name.stem} ({index}){name.suffix}")
                    try:os.link(Path(tmp)/str(i),path)
                    except FileExistsError:continue
                    created.append(path);break
                else:raise ValueError("Unable to allocate a unique filename")
        except BaseException:
            for path in created:path.unlink(missing_ok=True)
            raise
    stream.write(frame(("saved/"+g["id"]).encode()));stream.flush()
    return {"saved":len(files),"bytes":total}


def pull(g,iface,dest,paired_client=None):
    ips=json.loads(cli("ip","-j","-4","address","show","dev",iface))[0]["addr_info"]
    local=next(a for a in ips if a["scope"]=="global")
    subnet=ipaddress.ip_interface(f"{local['local']}/{local['prefixlen']}").network
    if paired_client is not None:
        host=ipaddress.ip_address(paired_client)
        if (str(subnet)!="10.77.42.0/29" or local["local"]!="10.77.42.1" or
                str(host) not in {f"10.77.42.{i}" for i in range(2,7)}):
            raise ValueError("The paired phone is outside the desktop call group")
    else:
        opts=cli("nmcli","-g","DHCP4.OPTION","device","show",iface,check=False)
        options=re.findall(r"(?:dhcp_server_identifier|routers)\s*=\s*(\d+\.\d+\.\d+\.\d+)",opts)
        hosts=[ipaddress.ip_address(i) for i in options]+[subnet.network_address+1]
        host=next(ip for ip in hosts if ip in subnet and ip.is_private and str(ip)!=local["local"])
    route=json.loads(cli("ip","-j","-4","route","get",str(host)))[0]
    if route["dev"]!=iface or "gateway" in route:raise ValueError("Sender is not on the direct interface")
    context=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);context.check_hostname=False;context.verify_mode=ssl.CERT_NONE
    deadline=time.monotonic()+15
    while True:
        raw=socket.socket()
        try:
            raw.settimeout(3);raw.bind((local["local"],0))
            raw.setsockopt(socket.SOL_SOCKET,socket.SO_BINDTODEVICE,iface.encode()+b"\x00");raw.connect((str(host),43891));break
        except OSError:
            raw.close()
            if time.monotonic()>deadline:raise ValueError("Sender did not start its file server")
            time.sleep(.3)
    with raw,context.wrap_socket(raw,server_hostname=None) as conn:
        conn.settimeout(30)
        cert=x509.load_der_x509_certificate(conn.getpeercert(binary_form=True))
        key=cert.public_key().public_bytes(Encoding.DER,PublicFormat.SubjectPublicKeyInfo)
        pin=base64.urlsafe_b64encode(hashlib.sha256(key).digest()).rstrip(b"=").decode()
        if not hmac.compare_digest(pin,g["pin"]):raise ValueError("Sender TLS identity did not match")
        with conn.makefile("rwb") as stream:result=save_stream(stream,dest,g)
        return dict(result,interface=iface,client=local["local"],senderHost=str(host))


def receive(g):
    if (str(uuid.UUID(g["id"]))!=g["id"] or not re.fullmatch(r"DIRECT-[A-Za-z0-9]{2}-PB[A-F0-9]{8}",g["ssid"])
        or not re.fullmatch(r"[A-Za-z0-9_-]{20,63}",g["psk"]) or g["port"]!=43891
        or not all(re.fullmatch(r"[A-Za-z0-9_-]{43}",g[k]) for k in ("pin","token"))):raise ValueError("Invalid transfer invitation")
    group_iface=g.get("interface","")
    root=cli("xdg-user-dir","DOWNLOAD",check=False)
    dest=(Path(root) if root and Path(root).is_absolute() and Path(root)!=Path.home() else Path.home()/"Downloads")/"PhoneBridge"
    if not re.fullmatch(r"p2p-[a-zA-Z0-9_.-]+",group_iface):
        raise ValueError("Missing authenticated Wi-Fi Direct interface")
    if "pairedClient" in g:
        if not re.search(r"^\s*type P2P-GO$",cli("iw","dev",group_iface,"info"),re.M):
            raise ValueError("The desktop is no longer the call group owner")
        return pull(g,group_iface,dest,paired_client=g["pairedClient"])
    device=p2p_device()
    iface=device.removeprefix("p2p-dev-")
    if iface==device or not re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}",iface):
        raise ValueError("Cannot identify the selected Wi-Fi radio")
    if (Path("/sys/class/net")/group_iface).is_dir():
        if (Path("/sys/class/net")/group_iface/"phy80211").resolve()!=(Path("/sys/class/net")/iface/"phy80211").resolve():
            raise ValueError("The invitation is on a different Wi-Fi radio")
    saved=str(uuid.UUID((STATE/"p2p-profile").read_text().strip()))
    if cli("nmcli","-g","connection.id","connection","show","uuid",saved)!=PROFILE:
        raise ValueError("The saved Wi-Fi Direct group changed")
    previous=cli("nmcli","-g","GENERAL.CON-UUID","device","show",iface,check=False)
    auto=cli("nmcli","-g","GENERAL.AUTOCONNECT","device","show",iface)
    profile=str(uuid.uuid4())
    if saved in cli("nmcli","-g","UUID","connection","show","--active").splitlines():
        cli("nmcli","--wait","10","connection","down","uuid",saved)
    nm_profile(g,profile)
    try:
        cli("nmcli","device","set",iface,"autoconnect","no")
        for _ in range(3):
            try:
                cli("nmcli","--wait","12","connection","up","uuid",profile,"ifname",iface)
                break
            except RuntimeError:
                cli("nmcli","device","wifi","rescan","ifname",iface,"ssid",g["ssid"],check=False)
                time.sleep(.5)
        else: raise ValueError("The PC could not join the sender’s Wi-Fi group")
        return pull(g,iface,dest)
    finally:
        cli("nmcli","--wait","7","connection","delete","uuid",profile,check=False)
        if re.fullmatch(r"[0-9a-fA-F-]{36}",previous):
            cli("nmcli","--wait","15","connection","up","uuid",previous,"ifname",iface,check=False)
        cli("nmcli","device","set",iface,"autoconnect",auto,check=False)


if __name__=="__main__":
    os.umask(0o077)
    signal.signal(signal.SIGTERM,lambda *_:sys.exit(1))
    try:
        result=receive(json.loads(sys.stdin.buffer.read(4096)))
        print(json.dumps(result),flush=True)
    except Exception as error:
        # NetworkManager and TLS exceptions can contain profile details. Export only our own errors.
        print(json.dumps({"error":str(error) if type(error) is ValueError and len(str(error))<105 else "Direct Wi-Fi transfer failed"}),flush=True)
        sys.exit(1)
