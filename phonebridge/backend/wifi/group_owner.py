"""Socket-activated Wi-Fi Direct group owner. Runtime inputs never name a device or command."""
import contextlib
import fcntl
import ipaddress
import json
import os
from pathlib import Path
import re
import select
import socket
import struct
import subprocess as sp
import sys
import tempfile
import time

SUBNET = ipaddress.ip_network("10.77.42.0/29")
IFACE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,14}")

def credentials(row):
    if (not isinstance(row, dict) or set(row) != {"ssid","passphrase"} or
        not isinstance(row["ssid"],str) or not re.fullmatch(r"DIRECT-[A-F0-9]{2}-PBPC[A-F0-9]{12}",row["ssid"]) or
        not isinstance(row["passphrase"],str) or not re.fullmatch(r"[a-zA-Z0-9_-]{43}",row["passphrase"])):
        raise ValueError("Invalid group request")
    return row["ssid"],row["passphrase"]

def run(*args):
    return sp.check_output(args, timeout=5, text=True, stderr=sp.DEVNULL).strip()

def radios():
    phy=iface=None
    items={}
    for line in run("/usr/bin/iw","dev").splitlines():
        s=line.strip()
        if s.startswith("phy#"): phy=s; iface=None
        if s.startswith("Unnamed/"): iface=None
        if s.startswith("Interface "):
            iface=s[10:];items[iface]={"phy":phy}
        if iface and s.startswith("type "):items[iface]["role"]=s[5:]
        if iface and s.startswith("ssid "):items[iface]["ssid"]=s[5:]
    return items

def available(iface,adopt=None):
    devices=radios()
    if devices.get(iface,{}).get("role")!="managed":return False
    for name,v in devices.items():
        if v["phy"]!=devices[iface]["phy"] or name==adopt:continue
        if v.get("role") in ("P2P-GO","AP"):return False
        if v.get("role")=="P2P-client":
            # mt7921 keeps an unassociated virtual client after an expired negotiation.
            # Leave it untouched. An associated or addressed client still reserves the radio.
            if not IFACE.fullmatch(name) or run("/usr/bin/iw","dev",name,"link")!="Not connected.":return False
            if any(row.get("addr_info") for row in json.loads(run("/usr/bin/ip","-j","addr","show","dev",name))):return False
    for route in json.loads(run("/usr/bin/ip","-j","-4","route","show","table","all")):
        dest=route.get("dst","default")
        if dest!="default" and ipaddress.ip_network(dest,strict=False).overlaps(SUBNET):return False
    return True

class Control:
    def __init__(self, path, tmp, local="control"):
        self.socket=socket.socket(socket.AF_UNIX,socket.SOCK_DGRAM)
        self.socket.settimeout(4)
        self.socket.bind(str(Path(tmp)/local))
        self.socket.connect(str(path))
    def ask(self, line):
        self.socket.send(line.encode("ascii"))
        reply=self.socket.recv(4096).decode("ascii").strip()
        if reply.startswith(("FAIL","UNKNOWN")):raise RuntimeError("The Wi-Fi driver declined "+line.split()[0]+(" "+line.split()[2] if line.startswith("SET_NETWORK ") else ""))
        return reply
    def ok(self,line):
        if self.ask(line)!="OK":raise RuntimeError("Unexpected Wi-Fi driver response")

def started_group(event,ssid):
    match=re.search(rb'(?:^|>)P2P-GROUP-STARTED ([a-zA-Z0-9_.-]{1,15}) GO ssid="([^"]+)"',event)
    return match[1].decode() if match and match[2]==ssid.encode("ascii") else None

def supplicant_ssid(name):
    try:
        # Some nl80211 drivers omit an AP/GO's SSID from both variants of iw dev.
        status=run("/usr/bin/wpa_cli","-p","/run/wpa_supplicant","-i",name,"status")
        return next((line[5:] for line in status.splitlines() if line.startswith("ssid=")),None)
    except (OSError,sp.SubprocessError):return None

def serve(client,iface,tmp):
    # SO_PEERCRED is checked by main before reading anything.
    client.settimeout(3)
    with client.makefile("rb",buffering=0) as stream:
        raw=stream.readline(220)
    if not raw.endswith(b"\n"):raise ValueError("Invalid group request")
    ssid,psk=credentials(json.loads(raw))
    phy=radios()[iface]["phy"]
    def named():
        return next((name for name,v in radios().items() if IFACE.fullmatch(name) and v.get("role")=="P2P-GO"
                     and v["phy"]==phy and (v.get("ssid")==ssid or supplicant_ssid(name)==ssid)),None)
    group=named()
    if group and (run("/usr/bin/iw","dev",group,"station","dump") or
                  any(row.get("addr_info") for row in json.loads(run("/usr/bin/ip","-j","-4","addr","show","dev",group)))):
        raise RuntimeError("The matching group is already in use")
    if not available(iface,group):raise RuntimeError("Wi-Fi Direct is in use")
    base=Path("/run/wpa_supplicant")
    path=base/("p2p-dev-"+iface)
    path=path if path.is_socket() else base/iface
    ctrl=Control(path,tmp)
    net=None;index=None;dhcp=None;events=None;started=False
    def still_ours():
        if not group or not index:return False
        try:
            v=radios().get(group,{})
            return socket.if_nametoindex(group)==index and v.get("role")=="P2P-GO" and v.get("phy")==phy
        except OSError:return False
    try:
        if not group:
            events=Control(path,tmp,"events");events.ok("ATTACH")
            net=ctrl.ask("ADD_NETWORK")
            if not re.fullmatch(r"[0-9]{1,6}",net):raise RuntimeError("Could not allocate a private group")
            for key,value in (("ssid",ssid.encode().hex()),("psk",'"'+psk+'"'),("mode","3"),("key_mgmt","WPA-PSK"),
                              ("proto","RSN"),("pairwise","CCMP"),("group","CCMP"),("disabled","2")):
                ctrl.ok("SET_NETWORK "+net+" "+key+" "+value)
            ctrl.ok("P2P_GROUP_ADD persistent="+net);started=True
            deadline=time.monotonic()+9
            while time.monotonic()<deadline and not group:
                if select.select([events.socket],[],[],.3)[0]:
                    group=started_group(events.socket.recv(8192),ssid)
                if not group:group=named()
        if not group:raise RuntimeError("The driver did not identify the requested Wi-Fi Direct group")
        index=socket.if_nametoindex(group)
        if not still_ours():raise RuntimeError("Wi-Fi Direct changed during group formation")
        run("/usr/bin/ip","-4","address","add","10.77.42.1/29","dev",group)
        dhcp=sp.Popen(["/usr/bin/dnsmasq","--keep-in-foreground","--conf-file=/dev/null","--port=0","--no-hosts",
                       "--no-resolv","--pid-file=","--interface="+group,"--bind-interfaces","--except-interface=lo","--leasefile-ro",
                       "--dhcp-range=10.77.42.2,10.77.42.6,255.255.255.248,1h","--dhcp-option=3","--dhcp-option=6"],
                      stdin=sp.DEVNULL,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
        time.sleep(.3)
        if dhcp.poll() is not None:raise RuntimeError("DHCP could not start on the Wi-Fi Direct interface")
        client.sendall(b"READY\n")
        deadline=time.monotonic()+70
        while time.monotonic()<deadline and dhcp.poll() is None and still_ours():
            if select.select([client],[],[],2)[0]:break
            if re.search(r"^Station ",run("/usr/bin/iw","dev",group,"station","dump"),re.M):
                deadline=time.monotonic()+18
    finally:
        if dhcp is not None and dhcp.poll() is None:
            dhcp.terminate()
            try:dhcp.wait(timeout=2)
            except sp.TimeoutExpired:dhcp.kill();dhcp.wait()
        with contextlib.suppress(Exception):
            if still_ours():ctrl.ok("P2P_GROUP_REMOVE "+group)
            elif started and not index:
                # The event can race a driver timeout. Never remove an unidentified interface.
                late=named()
                if late:ctrl.ok("P2P_GROUP_REMOVE "+late)
        if events: events.socket.close()
        if net and re.fullmatch(r"[0-9]{1,6}",net):
            with contextlib.suppress(Exception):ctrl.ok("REMOVE_NETWORK "+net)
        ctrl.socket.close()

def main():
    uid=int(sys.argv[1])
    if not 0<uid<2**31 or os.geteuid()!=0 or os.getenv("LISTEN_PID")!=str(os.getpid()) or os.getenv("LISTEN_FDS")!="1":
        raise SystemExit("Use the configured per-user system socket")
    iface=Path("/etc/phonebridge-p2p/"+str(uid)+".interface").read_text().strip()
    if not IFACE.fullmatch(iface):raise SystemExit("Invalid configured interface")
    os.umask(0o077)
    with socket.socket(fileno=3) as listener, listener.accept()[0] as client:
        _,peer,_=struct.unpack("3i",client.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))
        if peer!=uid:return
        try:
            with open("/run/phonebridge-p2p/owner.lock","a") as lock,tempfile.TemporaryDirectory(dir="/run/phonebridge-p2p",prefix="phonebridge-go-") as tmp:
                fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
                serve(client,iface,tmp)
        except (ValueError,OSError,RuntimeError,sp.SubprocessError) as error:
            message=str(error) if type(error) is RuntimeError else "The Wi-Fi Direct owner is unavailable"
            print(message,file=sys.stderr,flush=True)
            with contextlib.suppress(OSError):client.sendall(b"UNAVAILABLE\n")
if __name__=="__main__":main()
