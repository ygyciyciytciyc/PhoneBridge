"""Manage the private PhoneBridge Wi-Fi AP through the logged-in user's NetworkManager."""
import argparse
import getpass
import ipaddress
import json
import os
import re
import secrets
import socket
import subprocess
import tempfile
import uuid
from pathlib import Path

PROFILE = "PhoneBridge Direct"
SUBNET = ipaddress.ip_network("10.77.42.0/29")
HOST = str(SUBNET[1])
BASE = Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local/state")) / "phonebridge"
CONFIG = BASE / "direct-wifi.json"
NM = "org.freedesktop.NetworkManager"


def cli(*args, check=True):
    return subprocess.run(list(args), check=check, capture_output=True, text=True, env={**os.environ, "LC_ALL": "C"}).stdout.strip()


def devices():
    items = cli("nmcli", "-t", "-f", "DEVICE,TYPE", "device").splitlines()
    return [s.rsplit(":", 1)[0] for s in items if s.endswith(":wifi")]


def radio_plans(info, eht_only=False):
    """Offer channels the current regulatory domain and AP driver can initiate."""
    modes = re.search(r"Supported interface modes:(.*?)(?:\n\s*Band \d+:|\n\s*valid interface combinations:)", info, re.S)
    if not modes or not re.search(r"^\s*\* AP\s*$", modes[1], re.M):
        return []
    allowed = set()
    for block in re.split(r"^\s*Band \d+:\s*$", info, flags=re.M)[1:]:
        eht_modes = re.findall(r"EHT Iftypes:([^\n]*)", block)
        if eht_only and not any("AP" in [mode.strip() for mode in row.split(",")] for row in eht_modes):
            continue
        for line in block.splitlines():
            freq = re.search(r"\* (\d+)(?:\.0)? MHz \[\d+\]", line)
            if freq and not any(flag in line.lower() for flag in ("disabled", "no ir", "passive scan", "radar detection")):
                allowed.add(int(freq[1]))
    options = []
    # One legal 80 MHz block per band is sufficient; prefer a 6 GHz preferred scanning channel.
    for band, blocks in (("6GHz", [(5955+80*n, 5+16*n) for n in range(14)]),
                         ("a", [(5180,36),(5745,149)])):
        for start, channel in blocks:
            if all(start + offset in allowed for offset in (0,20,40,60)):
                options.append((band,channel,80))
                break
    for band, choices in (("a", [(5180,36),(5220,44),(5745,149)]), ("bg", [(2412,1),(2437,6),(2462,11)])):
        if eht_only and band == "bg":
            continue
        for freq, channel in choices:
            if freq in allowed:
                options.append((band,channel,20))
                break
    return options


def request_eht(interface, release=False):
    endpoint = Path(f"/run/phonebridge-eht-{os.getuid()}.sock")
    if not endpoint.is_socket():
        return None
    try:
        with socket.socket(socket.AF_UNIX) as sock:
            sock.settimeout(45)
            sock.connect(str(endpoint))
            sock.sendall((("release " if release else "")+interface+"\n").encode())
            reply = sock.makefile("rb").readline(128)
            plan = json.loads(reply)
            if release:
                return plan=="released"
            if isinstance(plan,list) and len(plan)==3:
                return plan
    except (OSError,ValueError):
        pass
    return None

def write_config(data):
    BASE.mkdir(mode=0o700,parents=True,exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w",dir=BASE,delete=False) as out:
        os.fchmod(out.fileno(),0o600)
        json.dump(data,out)
        out.flush()
        os.fsync(out.fileno())
    os.replace(out.name,CONFIG)


def store_profile(config, plan):
    from gi.repository import Gio, GLib
    v=GLib.Variant
    band, channel, width=plan
    settings={
        "connection":{"id":v("s",PROFILE),"uuid":v("s",config["uuid"]),"type":v("s","802-11-wireless"),
                      "autoconnect":v("b",True),"autoconnect-priority":v("i",900),"permissions":v("as",["user:"+getpass.getuser()+":"])},
        "802-11-wireless":{"ssid":v("ay",config["ssid"].encode()),"mode":v("s","ap"),"band":v("s",band),
                           "channel":v("u",channel),"channel-width":v("i",width),"powersave":v("u",2),"ap-isolation":v("i",1)},
        "802-11-wireless-security":{"key-mgmt":v("s","sae"),"pmf":v("i",3),"proto":v("as",["rsn"]),
                                  "pairwise":v("as",["ccmp"]),"group":v("as",["ccmp"]),"psk":v("s",config["passphrase"])},
        "ipv4":{"method":v("s","shared"),"address-data":v("aa{sv}",[{"address":v("s",HOST),"prefix":v("u",SUBNET.prefixlen)}]),
                "never-default":v("b",True),"shared-dhcp-range":v("s",f"{SUBNET[2]},{SUBNET[-2]}")},
        "ipv6":{"method":v("s","disabled")}
    }
    bus=Gio.bus_get_sync(Gio.BusType.SYSTEM,None)
    paths=(line.split(":",1) for line in cli("nmcli","-t","-f","UUID,DBUS-PATH","connection","show").splitlines())
    path=next((path for ident,path in paths if ident==config["uuid"]),None)
    if path:
        iface=NM+".Settings.Connection"
        bus.call_sync(NM,path,iface,"Update",v("(a{sa{sv}})",(settings,)),None,Gio.DBusCallFlags.NONE,20000,None)
    else:
        bus.call_sync(NM,"/org/freedesktop/NetworkManager/Settings",NM+".Settings","AddConnection",
                      v("(a{sa{sv}})",(settings,)),None,Gio.DBusCallFlags.NONE,20000,None)


def up(interface=None):
    if CONFIG.is_file() and CONFIG.stat().st_mode & 0o077:
        raise ValueError("The direct Wi-Fi settings must be owner-only")
    config = json.loads(CONFIG.read_text()) if CONFIG.exists() else {}
    radios = devices()
    iface = interface or next((i for i in radios if i == config.get("interface")),None) or (radios[0] if len(radios)==1 else None)
    if iface not in radios:
        raise ValueError("Select the AP adapter with --interface")
    phy = (Path("/sys/class/net")/iface/"phy80211").resolve().name
    info = cli("iw","phy",phy,"info")
    plans = radio_plans(info)
    if not plans:
        raise ValueError("No legally initiating access-point channel is available on this adapter")
    active = cli("nmcli","-g","GENERAL.CON-UUID","device","show",iface)
    routes = json.loads(cli("ip","-j","-4","route","show"))
    if any(r.get("dst","default")!="default" and ipaddress.IPv4Network(r["dst"],strict=False).overlaps(SUBNET) and
           not (r.get("dev")==iface and (config.get("uuid")==active or config.get("backend")=="hostapd")) for r in routes):
        raise ValueError("The PhoneBridge direct subnet overlaps another active network")
    if not config:
        if PROFILE in cli("nmcli","-g","NAME","connection","show").splitlines():
            raise ValueError("An unmanaged connection has the PhoneBridge profile name")
        config = {"uuid":str(uuid.uuid4()),"ssid":"PhoneBridge-"+secrets.token_hex(3).upper(),
                  "passphrase":secrets.token_urlsafe(27),"previous":active if active!="--" else "","host":HOST}
        write_config(config)
    driver = (Path("/sys/class/net")/iface/"device/driver").resolve().name
    eht = request_eht(iface) if radio_plans(info,eht_only=True) else None
    if eht is not None:
        plan, backend = tuple(eht), "hostapd"
    else:
        backend = "NetworkManager"
        old = tuple(config.get("plan", []))
        if active == config["uuid"] and old in plans and config.get("driver",driver)==driver and config.get("backend",backend)==backend:
            plan = old
        else:
            for plan in plans:
                store_profile(config,plan)
                try:
                    cli("nmcli","--wait","20","connection","up","uuid",config["uuid"],"ifname",iface)
                    break
                except subprocess.CalledProcessError:
                    continue
            else:
                if active and active not in ("--",config["uuid"]):
                    cli("nmcli","--wait","20","connection","up","uuid",active,"ifname",iface,check=False)
                raise ValueError("NetworkManager could not start the AP on the available radio channels")
    if not any(a.get("local")==HOST and a.get("prefixlen")==SUBNET.prefixlen
               for dev in json.loads(cli("ip","-j","-4","address","show","dev",iface)) for a in dev.get("addr_info",[])):
        raise ValueError("The direct AP address is missing from its Wi-Fi interface")
    config.update(interface=iface,plan=list(plan),driver=driver,backend=backend)
    write_config(config)
    print(f"PhoneBridge AP active on {iface}, {plan[0]}, channel {plan[1]}, {plan[2]} MHz, {backend}, {HOST}")


def restore():
    config=json.loads(CONFIG.read_text())
    known=cli("nmcli","-g","connection.id","connection","show","uuid",config["uuid"],check=False)
    if known and known != PROFILE: raise ValueError("The saved profile now belongs to a different connection")
    if known: cli("nmcli","connection","modify","uuid",config["uuid"],"connection.autoconnect","no")
    active=cli("nmcli","-g","GENERAL.CON-UUID","device","show",config["interface"],check=False)
    if active==config["uuid"]:
        if config["previous"]:
            cli("nmcli","--wait","25","connection","up","uuid",config["previous"],"ifname",config["interface"])
        else:
            cli("nmcli","connection","down","uuid",config["uuid"])
    print("Restored the prior workstation Wi-Fi selection")


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("action",choices=("up","restore"))
    parser.add_argument("--interface")
    args=parser.parse_args()
    try:
        if args.action=="up": up(args.interface)
        else: restore()
    except (OSError,ValueError,subprocess.CalledProcessError) as error: raise SystemExit(str(error))
