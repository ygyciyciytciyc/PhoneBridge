"""Form a Wi-Fi Direct group with a selected phone using NetworkManager."""
from contextlib import contextmanager
import argparse
import getpass
import ipaddress
import json
import os
import re
import subprocess
import sys
import time
import uuid
from pathlib import Path

NM = "org.freedesktop.NetworkManager"
PROFILE = "PhoneBridge Wi-Fi Direct"
SUBNET = ipaddress.ip_network("10.77.42.0/29")
STATE = Path(os.environ.get("XDG_STATE_HOME", Path.home()/".local/state"))/"phonebridge"
MAC = re.compile(r"(?:[\da-fA-F]{2}:){5}[\da-fA-F]{2}")

def command(*args, check=True):
    result = subprocess.run(args, capture_output=True, text=True, timeout=70,
                            env={**os.environ, "LC_ALL":"C"})
    if check and result.returncode:
        raise RuntimeError(result.stderr.strip()[:300] or f"{args[0]} failed")
    return result.stdout.strip()

def p2p_device():
    devices = [line.rsplit(":",1)[0] for line in command("nmcli","-t","-f","DEVICE,TYPE","dev").splitlines()
               if line.endswith(":wifi-p2p")]
    if len(devices) != 1:
        raise ValueError("Select exactly one Wi-Fi Direct adapter for PhoneBridge")
    return devices[0]

def scan(iface, seconds=8, window=45):
    from gi.repository import Gio, GLib
    bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
    path = command("nmcli","-g","GENERAL.DBUS-PATH","device","show",iface)
    def call(target, interface, method, params):
        return bus.call_sync(NM,target,interface,method,params,None,Gio.DBusCallFlags.NONE,4000,None).unpack()
    p2p = NM+".Device.WifiP2P"
    call(path,p2p,"StartFind",GLib.Variant("(a{sv})",({"timeout":GLib.Variant("i",window)},)))
    prop = "org.freedesktop.DBus.Properties"
    time.sleep(seconds)
    peers = []
    for peer in call(path,prop,"Get",GLib.Variant("(ss)",(p2p,"Peers")))[0]:
        try:
            data = call(peer,prop,"GetAll",GLib.Variant("(s)",(NM+".WifiP2PPeer",)))[0]
        except GLib.Error:
            continue
        address = data.get("HwAddress","")
        if MAC.fullmatch(address):
            peers.append({"address":address.upper(), "name":data.get("Name") or address})
    return peers

@contextmanager
def migration():
    old = STATE/"direct-wifi.json"
    cfg = json.loads(old.read_text()) if old.is_file() else {}
    ident = cfg.get("uuid", "")
    active = command("nmcli","-t","-f","UUID,DEVICE","connection","show","--active").splitlines()
    iface = next((row.split(":",1)[1] for row in active if ident and row.startswith(ident+":")), "")
    completed = []
    if iface:
        auto=command("nmcli","-g","GENERAL.AUTOCONNECT","device","show",iface)
        setting=command("nmcli","-g","connection.autoconnect","connection","show","uuid",ident)
        command("nmcli","connection","modify","uuid",ident,"connection.autoconnect","no")
    try:
        if iface:
            command("nmcli","device","set",iface,"autoconnect","no")
            command("nmcli","--wait","12","connection","down","uuid",ident)
        yield completed
    finally:
        if iface and not completed:
            command("nmcli","connection","modify","uuid",ident,"connection.autoconnect",setting,check=False)
            command("nmcli","--wait","20","connection","up","uuid",ident,"ifname",iface,check=False)
        if iface: command("nmcli","device","set",iface,"autoconnect",auto,check=False)

def connect(iface, address):
    if not MAC.fullmatch(address):
        raise ValueError("Choose a phone by its Wi-Fi Direct device address")
    ident = str(uuid.uuid5(uuid.NAMESPACE_DNS,PROFILE+"/"+iface+"/"+address.upper()))
    active = command("nmcli","-t","-f","UUID,DEVICE","connection","show","--active").splitlines()
    for route in json.loads(command("ip","-j","-4","route","show")):
        dest=route.get("dst","default")
        if dest=="default" or not ipaddress.ip_network(dest,strict=False).overlaps(SUBNET):continue
        if any(row.startswith(ident+":") for row in active):return
        raise ValueError("Another network already uses the PhoneBridge group subnet")
    if ident not in command("nmcli","-g","UUID","connection","show").splitlines():
        command("nmcli","connection","add","type","wifi-p2p","ifname",iface,"con-name",PROFILE,
                "connection.uuid",ident,"connection.permissions","user:"+getpass.getuser(),
                "connection.autoconnect","no","wifi-p2p.peer",address,"wifi-p2p.wps-method","pbc",
                "ipv4.method","shared","ipv4.addresses","10.77.42.1/29","ipv4.never-default","yes",
                "ipv4.shared-dhcp-range","10.77.42.2,10.77.42.6","ipv6.method","disabled")
    command("nmcli","--wait","55","connection","up","uuid",ident,"ifname",iface)
    STATE.mkdir(mode=0o700,parents=True,exist_ok=True)
    (STATE/"p2p-profile").write_text(ident+"\n")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=("scan","choose","connect","resume","resume-selected"))
    parser.add_argument("address",nargs="?")
    args = parser.parse_args()
    iface = p2p_device()
    if args.action=="resume-selected":
        ident = str(uuid.UUID(args.address))
        peer = command("nmcli","-g","wifi-p2p.peer","--escape","no","connection","show","uuid",ident).upper()
        if ident != str(uuid.uuid5(uuid.NAMESPACE_DNS,PROFILE+"/"+iface+"/"+peer)):
            raise ValueError("This profile is not a saved PhoneBridge Wi-Fi Direct peer")
        if ident in command("nmcli","-g","UUID","connection","show","--active").splitlines():
            return
        for attempt in range(3):
            if any(item["address"]==peer for item in scan(iface,3,12)):
                connect(iface,peer)
                return
        raise ValueError("The saved Wi-Fi Direct radio did not appear")
    if args.action=="resume":
        saved=STATE/"p2p-profile"
        if saved.is_file():
            ident=str(uuid.UUID(saved.read_text().strip()))
            if ident not in command("nmcli","-g","UUID","con","show","--active").splitlines():
                peer=command("nmcli","-g","wifi-p2p.peer","--escape","no","connection","show","uuid",ident)
                if any(item["address"]==peer.upper() for item in scan(iface,4,8)):
                    connect(iface,peer)
        return
    if args.action=="scan":
        print(json.dumps(scan(iface)))
        return
    with migration() as completed:
        if choose_connection(iface,args.address if args.action=="connect" else None): completed.append(True)

def choose_connection(iface, address):
    if address is not None:
        connect(iface,address)
        return True
    found=scan(iface)
    if not found: raise ValueError("Tap Find nearby desktops in Companion, then search again.")
    options=[field for peer in found for field in (peer["address"],peer["name"])]
    chosen=command("zenity","--list","--title=Connect a phone over Wi-Fi Direct","--column=Address","--column=Phone",
                   "--hide-column=1","--print-column=1",*options,check=False)
    if chosen in {peer["address"] for peer in found}:
        connect(iface,chosen)
        return True
    return False

if __name__=="__main__":
    try: main()
    except Exception as error:
        if sys.argv[1:2]==["choose"]:
            subprocess.run(["zenity","--error","--title=Wi-Fi Direct","--text",str(error)],check=False)
        print(str(error),file=sys.stderr)
        sys.exit(1)
