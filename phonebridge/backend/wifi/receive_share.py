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
import sqlite3
import struct
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from cryptography import x509
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from wifi_p2p import NM, PROFILE, STATE, command as cli, owner_credentials, p2p_device

from file_web import Handoff, settings
from file_rtc import library

LIMIT=1 << 40
DEFAULT_FILES, MAX_FILES = 256, 2048
MANIFEST_BYTES, CURSOR_BYTES = 4*1024**2, MAX_FILES*48+64

def local_limit(g):
    n=g.get("localMaxFiles",DEFAULT_FILES)
    if type(n) is not int or not 1<=n<=MAX_FILES:raise ValueError("Invalid local file count limit")
    return n

class LinkLost(ValueError): pass

class DirectStream:
    """Distinguish a failed socket from a full disk or a rejected manifest."""
    def __init__(self,stream):self.stream=stream
    def _io(self,method,*a):
        try:return getattr(self.stream,method)(*a)
        except (OSError,ValueError) as e:raise LinkLost("File stream interrupted. Retry to resume.") from e
    def read(self,n):return self._io("read",n)
    def write(self,b):return self._io("write",b)
    def flush(self):return self._io("flush")

def put_header(s,b):s.write(frame(b));s.flush()
def negotiate(h,stream):h.setup(lambda:read_header(stream),lambda data:put_header(stream,data))

def band_mask(phy,sae):
    freqs=[int(m[1]) for line in phy.splitlines() if "(disabled)" not in line for m in [re.search(r"^\s*\*\s*(\d+) MHz\s+\[",line)] if m]
    return (1 if any(5000<=x<5925 for x in freqs) else 0)|(2 if sae and any(5925<=x<=7125 for x in freqs) else 0)

def supported_bands():
    try:
        iface=p2p_device().removeprefix("p2p-dev-")
        if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}",iface):return 0
        phy=(Path("/sys/class/net")/iface/"phy80211").resolve(strict=True).name
        if not re.fullmatch(r"phy\d+",phy):return 0
        info=cli("iw","phy",phy,"info");sae=False
        try:
            from gi.repository import Gio, GLib
            bus=Gio.bus_get_sync(Gio.BusType.SYSTEM,None);svc="fi.w1.wpa_supplicant1";root="/fi/w1/wpa_supplicant1"
            obj=bus.call_sync(svc,root,svc,"GetInterface",GLib.Variant("(s)",(iface,)),None,Gio.DBusCallFlags.NONE,1600,None).unpack()[0]
            capabilities=bus.call_sync(svc,obj,"org.freedesktop.DBus.Properties","Get",GLib.Variant("(ss)",(svc+".Interface","Capabilities")),None,Gio.DBusCallFlags.NONE,1600,None).unpack()[0]
            sae="sae" in [s.lower() for s in capabilities.get("KeyMgmt",[])]
        except (ImportError,RuntimeError,ValueError,TypeError,AttributeError):pass
        except Exception:pass  # No supplicant permission means no claim of SAE.
        return band_mask(info,sae)
    except (OSError,ValueError,RuntimeError):return 0

def nm_profile(g, profile_id, security="wpa-psk"):
    from gi.repository import Gio, GLib
    v=GLib.Variant
    settings={"connection":{"id":v("s","PhoneBridge incoming files"),"uuid":v("s",profile_id),"type":v("s","802-11-wireless"),"autoconnect":v("b",False),"permissions":v("as",["user:"+getpass.getuser()+":"])},
              "802-11-wireless":{"ssid":v("ay",g["ssid"].encode()),"mode":v("s","infrastructure"),"hidden":v("b",True)},
              "802-11-wireless-security":{"key-mgmt":v("s",security),"psk":v("s",g["psk"])},
              "ipv4":{"method":v("s","auto"),"never-default":v("b",True),"ignore-auto-dns":v("b",True)},
              "ipv6":{"method":v("s","disabled")}}
    if security=="sae":settings["802-11-wireless-security"]["pmf"]=v("i",3)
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
        if not part:raise LinkLost("File stream interrupted")
        buf.extend(part)
    return bytes(buf)


def frame(data):
    return struct.pack("!I",len(data))+data


def read_header(stream,limit=65536):
    n=struct.unpack("!I",read_exact(stream,4))[0]
    if not 1<=n<=limit:raise ValueError("Invalid header size")
    return read_exact(stream,n)


def safe_name(name):
    if not isinstance(name,str) or not 1<=len(name)<=256:raise ValueError("Invalid filename")
    name=re.sub(r'[\x00-\x1f\x7f<>:"|?*]',"_",name.replace("\\","/").rsplit("/",1)[-1]).strip().strip(".")
    return (name or "Shared file").encode()[:180].decode(errors="ignore")


def save_stream(stream,dest,g,progress=None,handoff=None):
    resume = g.get("version",1) >= 2
    web=handoff is not None and g.get("version",1)>=3
    stream.write(struct.pack("!I",0x50424633 if web else 0x50424632 if resume else 0x50424631)+frame(g["token"].encode()));stream.flush()
    files=json.loads(read_header(stream,MANIFEST_BYTES))
    limit=local_limit(g)
    if not isinstance(files,list) or not files:raise ValueError("Invalid file count")
    if len(files)>limit:
        if resume:put_header(stream,f"limit/{limit}".encode())
        raise ValueError(f"This PC allows {limit} files per transfer. Raise Files per transfer or send fewer files.")
    for item in files:
        if type(item.get("size")) is not int or not 0<=item["size"]<=LIMIT or not re.fullmatch(r"[a-f0-9]{64}",item.get("hash","")):
            raise ValueError("Invalid file metadata")
        safe_name(item["name"])
    total=sum(item["size"] for item in files)
    if total>LIMIT:raise ValueError("Selection exceeds 1 TiB")
    dest.mkdir(mode=0o700,parents=True,exist_ok=True)
    if resume:
        try:return save_resumable(stream,dest,g,files,total,progress,(lambda:negotiate(handoff,stream)) if web else None)
        except LinkLost:
            if not web or not handoff.armed:raise
            def again(s):
                if json.loads(read_header(s,MANIFEST_BYTES))!=files:raise ValueError("Transfer manifest changed")
                return save_resumable(s,dest,g,files,total,progress)
            return handoff.resume(again)
    written=0
    last=time.monotonic()
    if progress: progress(0,total,len(files))
    created=[]
    with tempfile.TemporaryDirectory(prefix=".receiving-",dir=dest) as tmp:
        for i,item in enumerate(files):
            remaining=item["size"];sha=hashlib.sha256()
            with (Path(tmp)/str(i)).open("xb") as out:
                while remaining:
                    data=read_exact(stream,min(remaining,128*1024))
                    out.write(data);sha.update(data);remaining-=len(data);written+=len(data)
                    current=time.monotonic()
                    if progress and (current-last>=.4 or written==total):
                        progress(written,total,len(files));last=current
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


def receiving_folder(dest, name):
    """Normal XDG folders. Local extension overrides use absolute paths chosen by the desktop user."""
    ext=Path(name).suffix.lstrip(".").lower()
    cfg=Path(os.environ.get("XDG_CONFIG_HOME",Path.home()/".config"))/"phonebridge"/"receiving-folders.json"
    try:
        routes=json.loads(cfg.read_text())
        if ext in routes:
            path=Path(routes[ext]).expanduser()
            if not path.is_absolute(): raise ValueError("A configured receiving folder must be absolute")
            return path
    except FileNotFoundError: pass
    groups={
        "PICTURES":"jpg jpeg jpe jfif png webp gif bmp heic heif avif tiff tif dng raw cr2 cr3 nef arw rw2 raf",
        "DOCUMENTS":"pdf txt text csv tsv md rtf doc docx docm dot dotx odf odt ods odp odg odb odc odm ott ots otp ppt pptx pptm pps ppsx xls xlsx xslx xlsm xlsb xlt xltx epub pages numbers key",
        "VIDEOS":"mp4 m4v mov mkv webm 3gp avi mpg mpeg","MUSIC":"mp3 m4a aac flac wav ogg opus aiff mid midi"}
    kind=next((k for k,v in groups.items() if ext in v.split()),None)
    if not kind:return dest.parent
    value=cli("xdg-user-dir",kind,check=False)
    return Path(value) if value and Path(value).is_absolute() and Path(value)!=Path.home() else Path.home()/kind.title()


def save_resumable(stream,dest,g,files,total,progress,after_plan=None):
    import fcntl
    state=dest/".resume";state.mkdir(mode=0o700,exist_ok=True)
    identity=hashlib.sha256(g["pin"].encode()).hexdigest()
    with (state/"lock").open("a+b") as lock, sqlite3.connect(state/"index.sqlite") as db:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        db.execute("create table if not exists received(hash text,size integer,path text, primary key(hash,size))")
        cursors=[];parts=[];known=set();staged=[]
        for item in files:
            h=item["hash"];size=item["size"];k=(h,size)
            part=state/(identity+"-"+h+"-"+str(size)+".part");parts.append(part)
            skipped=k in known
            if not skipped:
                row=db.execute("select path from received where hash=? and size=?",k).fetchone()
                if row:
                    old=Path(row[0])
                    try:
                        if not old.is_symlink() and old.stat().st_size==size:
                            with old.open("rb") as check:skipped=hmac.compare_digest(hashlib.file_digest(check,"sha256").hexdigest(),h)
                    except (FileNotFoundError,PermissionError):pass
            if not skipped:
                # Earlier versions saved completed files directly in this folder.
                for old in dest.iterdir():
                    if old.name.startswith(".") or old.is_symlink() or not old.is_file():continue
                    try:
                        if old.stat().st_size!=size:continue
                        with old.open("rb") as check:match=hmac.compare_digest(hashlib.file_digest(check,"sha256").hexdigest(),h)
                    except (FileNotFoundError,PermissionError):continue
                    if match:
                        db.execute("insert or replace into received values (?,?,?)",(h,size,str(old)));db.commit();skipped=True;break
            known.add(k)
            if part.is_symlink():raise ValueError("Unsafe partial file")
            offset=part.stat().st_size if part.is_file() else 0
            if offset>size:part.unlink();offset=0
            cursors.append({"offset":size if skipped else offset,"skip":skipped})
        stream.write(frame(json.dumps(cursors,separators=(",",":")).encode()));stream.flush()
        if after_plan:after_plan()
        saved=sum(x["offset"] for x in cursors);last=time.monotonic()
        if progress:progress(saved,total,len(files))
        for item,c,part in zip(files,cursors,parts):
            if c["skip"]:continue
            sha=hashlib.sha256()
            with part.open("a+b") as out:
                os.fchmod(out.fileno(),0o600);out.seek(0)
                for block in iter(lambda:out.read(1024*1024),b""):sha.update(block)
                left=item["size"]-c["offset"]
                while left:
                    block=stream.read(min(left,256*1024))
                    if not block:raise LinkLost("File stream interrupted. Retry to resume.")
                    out.write(block);sha.update(block);left-=len(block);saved+=len(block)
                    now=time.monotonic()
                    if progress and (now-last>=.4 or saved==total):progress(saved,total,len(files));last=now
                out.flush();os.fsync(out.fileno())
            if not hmac.compare_digest(sha.hexdigest(),item["hash"]):
                part.unlink();raise ValueError("File checksum mismatch")
            staged.append((part,item))
        for part,item in staged:
            name=Path(safe_name(item["name"]));folder=receiving_folder(dest,name.name);folder.mkdir(parents=True,exist_ok=True)
            for n in range(10000):
                path=folder/(name.name if not n else f"{name.stem} ({n}){name.suffix}")
                try:os.link(part,path)
                except FileExistsError:continue
                except OSError as e:
                    import errno, shutil
                    if e.errno!=errno.EXDEV:raise
                    # A different mount requires a local copy. Publish only after it has been synced.
                    with tempfile.NamedTemporaryFile(dir=folder,prefix=".phonebridge-",delete=False) as tmp:
                        tmpname=Path(tmp.name)
                        try:
                            with part.open("rb") as src:shutil.copyfileobj(src,tmp,1024*1024)
                            tmp.flush();os.fsync(tmp.fileno())
                            try:os.link(tmpname,path)
                            except FileExistsError:continue
                        finally:tmpname.unlink(missing_ok=True)
                break
            else:raise ValueError("No unused filename")
            db.execute("insert or replace into received values (?,?,?)",(item["hash"],item["size"],str(path)));db.commit();part.unlink()
        stream.write(frame(("saved/"+g["id"]).encode()));stream.flush()
        return {"saved":len(files),"bytes":total,"skipped":sum(x["skip"] for x in cursors),"reused":sum(x["offset"] for x in cursors)}


def send_upload(stream,g,progress,handoff):
    paths=g["localUpload"];rows=g["localFiles"]
    if not isinstance(paths,list) or not isinstance(rows,list) or not 1<=len(rows)==len(paths)<=local_limit(g):raise ValueError("Invalid selected files")
    total=0
    for p,item in zip(paths,rows):
        f=Path(p)
        if not f.is_absolute() or f.name!=item["name"] or not f.is_file() or f.stat().st_size!=item["size"] or not re.fullmatch(r"[a-f0-9]{64}",item["hash"]):raise ValueError("Selected file changed")
        total+=item["size"]
    if total>LIMIT:raise ValueError("Selection exceeds 1 TiB")
    def leg(s,local):
        meta=json.dumps(rows,separators=(",",":"),ensure_ascii=False).encode()
        if len(meta)>MANIFEST_BYTES:raise ValueError("File metadata exceeds the transfer limit")
        put_header(s,meta)
        reply=read_header(s,CURSOR_BYTES)
        if re.fullmatch(rb"limit/[0-9]{1,4}",reply):raise ValueError("The phone allows "+reply[6:].decode()+" files per transfer")
        plan=json.loads(reply)
        if not isinstance(plan,list) or len(plan)!=len(rows):raise ValueError("Invalid resume request")
        for c,r in zip(plan,rows):
            if (not isinstance(c,dict) or type(c.get("offset")) is not int or type(c.get("skip")) is not bool or
                not 0<=c["offset"]<=r["size"] or c["skip"] and c["offset"]!=r["size"]):raise ValueError("Invalid resume offset")
        if local:
            if handoff:negotiate(handoff,s)
            else:
                if read_header(s) not in (b"internet",b"local"):raise ValueError("Invalid connection choice")
                put_header(s,b"local")
        reused=sum(c["offset"] for c in plan);done=reused;last=0
        if progress:progress(done,total,len(rows))
        for p,c,r in zip(paths,plan,rows):
            with open(p,"rb") as f:
                if os.fstat(f.fileno()).st_size!=r["size"]:raise ValueError("Selected file changed")
                f.seek(c["offset"]);remaining=r["size"]-c["offset"]
                while remaining:
                    data=f.read(min(remaining,128*1024))
                    if not data:raise ValueError("Selected file changed")
                    s.write(data);remaining-=len(data);done+=len(data)
                    if progress and (time.monotonic()-last>.4 or done==total):progress(done,total,len(rows));last=time.monotonic()
        s.flush()
        if read_header(s)!=("saved/"+g["id"]).encode():raise ValueError("The phone did not confirm delivery")
        return {"saved":len(rows),"bytes":total,"reused":reused,"skipped":sum(c["skip"] for c in plan)}
    stream.write(struct.pack("!I",0x50425533)+frame(g["token"].encode()));stream.flush()
    try:return leg(stream,True)
    except LinkLost:
        if handoff is None or not handoff.armed:raise
        return handoff.resume(lambda s:leg(s,False))

def pull(g,iface,dest,paired_client=None,progress=None,release_nearby=lambda:None):
    ips=json.loads(cli("ip","-j","-4","address","show","dev",iface))[0]["addr_info"]
    required_local = None
    if paired_client is not None:
        required_local = "192.168.49.250" if paired_client == "192.168.49.1" else "10.77.42.1"
    local = next((a for a in ips if a["scope"] == "global" and
                  (required_local is None or a["local"] == required_local)), None)
    if local is None:
        raise ValueError("The paired phone is outside the desktop call group" if required_local else "The direct interface has no IPv4 address")
    subnet=ipaddress.ip_interface(f"{local['local']}/{local['prefixlen']}").network
    if paired_client is not None:
        host=ipaddress.ip_address(paired_client)
        phone_owner=(str(subnet)=="192.168.49.250/32" and str(host)=="192.168.49.1")
        pc_owner=(iface!="pb-share0" and str(subnet)=="10.77.42.0/29" and local["local"]=="10.77.42.1" and
                  str(host) in {f"10.77.42.{i}" for i in range(2,7)})
        if not (phone_owner or pc_owner):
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
        conn.settimeout(600 if g.get("version",1)>=2 else 30)
        cert=x509.load_der_x509_certificate(conn.getpeercert(binary_form=True))
        key=cert.public_key().public_bytes(Encoding.DER,PublicFormat.SubjectPublicKeyInfo)
        pin=base64.urlsafe_b64encode(hashlib.sha256(key).digest()).rstrip(b"=").decode()
        if not hmac.compare_digest(pin,g["pin"]):raise ValueError("Sender TLS identity did not match")
        conn.setsockopt(socket.SOL_SOCKET,socket.SO_KEEPALIVE,1)
        conn.setsockopt(socket.IPPROTO_TCP,socket.TCP_KEEPIDLE,10);conn.setsockopt(socket.IPPROTO_TCP,socket.TCP_KEEPINTVL,3)
        conn.setsockopt(socket.IPPROTO_TCP,socket.TCP_KEEPCNT,3);conn.setsockopt(socket.IPPROTO_TCP,socket.TCP_USER_TIMEOUT,15000)
        sending="localUpload" in g; h=None
        def drop():
            try:conn.shutdown(socket.SHUT_RDWR)
            except OSError:pass
        if g.get("version",1)>=3 and settings()[0]:
            try:library();h=Handoff(g,sending,drop,iface)
            except (OSError,AttributeError):pass
        if h:h.release_nearby=release_nearby
        success=False
        try:
            with conn.makefile("rwb") as f:
                stream=DirectStream(f);result=send_upload(stream,g,progress,h) if sending else save_stream(stream,dest,g,progress,h)
            success=True
            return dict(result,interface=iface,client=local["local"],senderHost=str(host),method=h.method if h and h.method else "Wi-Fi Direct")
        finally:
            if h:h.close(not success)


def paired_phone_station(iface):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,14}", iface):
        return False
    if not re.search(r"^\s*type managed$", cli("iw", "dev", iface, "info"), re.M):
        return False
    if iface == "pb-share0":
        return True
    # A borrowed station must still be associated with the selected, enrolled phone's group.
    with sqlite3.connect((STATE/"bridge.sqlite").as_uri()+"?mode=ro", uri=True) as db:
        row = db.execute("SELECT d.secret FROM share_discovery d JOIN phone USING(pub) "
                         "JOIN config c ON c.k='selectedPhone' AND c.v=d.pub").fetchone()
    if not row:
        return False
    expected = owner_credentials(base64.urlsafe_b64decode(row[0]+"="), phone=True)["ssid"]
    association = cli("iw", "dev", iface, "link").splitlines()
    return any(line.strip() == "SSID: "+expected for line in association)

def receive(g,progress=None):
    if (str(uuid.UUID(g["id"]))!=g["id"] or not re.fullmatch(r"DIRECT-[A-Za-z0-9]{2}-PB[A-F0-9]{8}",g["ssid"])
        or not re.fullmatch(r"[A-Za-z0-9_-]{20,63}",g["psk"]) or g["port"]!=43891
        or not all(re.fullmatch(r"[A-Za-z0-9_-]{43}",g[k]) for k in ("pin","token"))):raise ValueError("Invalid transfer invitation")
    group_iface=g.get("interface","")
    root=cli("xdg-user-dir","DOWNLOAD",check=False)
    dest=(Path(root) if root and Path(root).is_absolute() and Path(root)!=Path.home() else Path.home()/"Downloads")/"PhoneBridge"
    if g.get("pairedClient")=="192.168.49.1" or group_iface=="pb-share0":
        if g.get("pairedClient")!="192.168.49.1" or not paired_phone_station(group_iface):
            raise ValueError("Missing authenticated phone-owned group")
        return pull(g,group_iface,dest,paired_client=g["pairedClient"],progress=progress)
    if not re.fullmatch(r"p2p-[a-zA-Z0-9_.-]+",group_iface):
        raise ValueError("Missing authenticated Wi-Fi Direct interface")
    if "pairedClient" in g:
        if not re.search(r"^\s*type P2P-GO$",cli("iw","dev",group_iface,"info"),re.M):
            raise ValueError("The desktop is no longer the call group owner")
        return pull(g,group_iface,dest,paired_client=g["pairedClient"],progress=progress)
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
    released=False
    def restore_wlan():
        nonlocal released
        if released:return
        released=True
        cli("nmcli","--wait","7","connection","delete","uuid",profile,check=False)
        if re.fullmatch(r"[0-9a-fA-F-]{36}",previous):
            cli("nmcli","--wait","15","connection","up","uuid",previous,"ifname",iface,check=False)
        cli("nmcli","device","set",iface,"autoconnect",auto,check=False)
    try:
        cli("nmcli","device","set",iface,"autoconnect","no")
        modern=g.get("version",1)>=3 and int(g.get("bands",0))&2 and supported_bands()&2
        modes=(["sae","wpa-psk"] if modern else ["wpa-psk"])
        joined=False
        for mode in modes:
            nm_profile(g,profile,mode)
            for _ in range(2 if mode=="sae" else 3):
                try:
                    cli("nmcli","--wait",("8" if mode=="sae" else "12"),"connection","up","uuid",profile,"ifname",iface)
                    joined=True;break
                except RuntimeError:
                    cli("nmcli","device","wifi","rescan","ifname",iface,"ssid",g["ssid"],check=False)
                    time.sleep(.5)
            if joined:break
            cli("nmcli","--wait","5","connection","delete","uuid",profile,check=False);profile=str(uuid.uuid4())
        if not joined:raise ValueError("The PC could not join the sender’s Wi-Fi group")
        return pull(g,iface,dest,progress=progress,release_nearby=restore_wlan)
    finally:restore_wlan()


if __name__=="__main__":
    if sys.argv[1:]==["--bands"]:print(supported_bands());sys.exit(0)
    if len(sys.argv)>1:sys.exit(2)
    os.umask(0o077)
    signal.signal(signal.SIGTERM,lambda *_:sys.exit(1))
    try:
        def notify(written,total,count):
            print("PB_PROGRESS "+json.dumps({"bytes":written,"total":total,"count":count}),file=sys.stderr,flush=True)
        request_limit=16*1024**2  # local absolute paths plus bounded manifest, supplied by the daemon
        request=sys.stdin.buffer.read(request_limit+1)
        if len(request)>request_limit:raise ValueError("File selection too large")
        result=receive(json.loads(request),progress=notify)
        print(json.dumps(result),flush=True)
    except Exception as error:
        # NetworkManager and TLS exceptions can contain profile details. Export only our own errors.
        print(json.dumps({"error":str(error) if isinstance(error,(ValueError,OSError)) and type(error).__module__ in ("builtins","file_web","__main__") and getattr(error,"errno",None) is None and len(str(error))<105 else "File transfer interrupted. Retry to resume."}),flush=True)
        sys.exit(1)
