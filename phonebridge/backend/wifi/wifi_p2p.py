"""Form a Wi-Fi Direct group with a selected phone using NetworkManager."""
from contextlib import contextmanager
import argparse
import base64
import hashlib
import hmac
import sqlite3
import socket
import fcntl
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

class PhoneOwnsGroup(ValueError):pass

def command(*args, check=True, timeout=70):
    try:
        result = subprocess.run(args, capture_output=True, text=True, timeout=timeout,
                                env={**os.environ, "LC_ALL":"C"})
    except subprocess.TimeoutExpired:
        raise RuntimeError("The Wi-Fi Direct connection timed out. Check that the saved phone has Wi-Fi on and try again.") from None
    if check and result.returncode:
        if any(s in result.stderr.lower() for s in ("not authorized","permission denied")):
            raise RuntimeError("NetworkManager did not permit the Wi-Fi Direct connection for this user.")
        raise RuntimeError(f"{args[0]} could not complete the Wi-Fi Direct request. Check that both devices have Wi-Fi on.")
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

def profile_id(iface, address):
    return str(uuid.uuid5(uuid.NAMESPACE_DNS, PROFILE+"/"+iface+"/"+address.upper()))

def saved_peer(iface, ident):
    ident = str(uuid.UUID(ident))
    peer = command("nmcli","-g","wifi-p2p.peer","--escape","no","connection","show","uuid",ident).upper()
    if not MAC.fullmatch(peer) or ident != profile_id(iface, peer):
        raise ValueError("This profile is not a saved PhoneBridge Wi-Fi Direct peer")
    return ident, peer

def group_state(iface, ident):
    """NetworkManager can activate the shared IP even when the kernel reports a client."""
    selected = command("nmcli","-g","GENERAL.CON-UUID","device","show",iface)
    if selected in ("", "--"): return "down"
    if selected != ident: return "other"
    group = command("nmcli","-g","GENERAL.IP-IFACE","device","show",iface)
    if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}", group) or group == "--": return "pending"
    info = command("iw","dev",group,"info",check=False)
    role = re.search(r"^\s*type (\S+)\s*$",info,re.M)
    if not role: return "pending"
    if role[1] == "P2P-client": return "client"
    if role[1] != "P2P-GO": return "pending"
    addresses = json.loads(command("ip","-j","-4","addr","show","dev",group))
    if any(entry.get("local") == "10.77.42.1" and entry.get("prefixlen") == 29
           for dev in addresses if "UP" in dev.get("flags",[]) for entry in dev.get("addr_info",[])): return "ready"
    return "pending"

def reserve_repair(ident):
    marker = STATE/("p2p-repair-" + ident)
    now = time.time()
    try: previous = float(marker.read_text())
    except (OSError,ValueError): previous = 0
    if 0 <= now-previous < 120: return False
    marker.write_text(str(now))
    return True

@contextmanager
def adapter_lock(iface):
    STATE.mkdir(mode=0o700,parents=True,exist_ok=True)
    with (STATE/("p2p-connect-"+iface+".lock")).open("a") as lock:
        try: fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError: raise ValueError("A Wi-Fi Direct connection is already in progress. Try again shortly.") from None
        yield

def prepare(iface, ident):
    state = group_state(iface, ident)
    if state == "ready": return True
    if state == "other": raise ValueError("This adapter is busy with another Wi-Fi Direct connection.")
    if state == "pending": raise ValueError("Wi-Fi Direct is still configuring the selected group.")
    if state == "client":
        if not reserve_repair(ident):
            raise ValueError("The phone became group owner. Waiting before retrying the saved desktop connection.")
        if group_state(iface, ident) != "client":
            raise ValueError("The Wi-Fi Direct group changed. Try again shortly.")
        command("nmcli","--wait","12","connection","down","uuid",ident)
        # NetworkManager can report disconnected before the old supplicant group
        # finishes leaving. A new request in that window is immediately torn down.
        until=time.monotonic()+7;stable=0
        while time.monotonic()<until:
            if group_state(iface,ident)=="down":
                stable+=1
                if stable>=4:break
            else:stable=0
            time.sleep(.5)
        else:raise ValueError("The previous Wi-Fi Direct group has not finished disconnecting.")
    return False

def owner_credentials(secret,phone=False):
    if len(secret)!=32: raise ValueError("Invalid saved device key")
    def derive(label):
        path="desktop/phone-group/" if phone else "desktop/group/"
        return hmac.digest(secret,("PhoneBridge files v1\n"+path+label).encode(),hashlib.sha256)
    slug=derive("ssid").hex()[:14].upper()
    return {"ssid":"DIRECT-"+slug[:2]+("-PBPH" if phone else "-PBPC")+slug[2:],
            "passphrase":base64.urlsafe_b64encode(derive("psk")).rstrip(b"=").decode()}

def owner_announcement(secret,frequency,slot,live=False,phone=False,returning=False):
    if frequency and not 2412<=frequency<=7125:raise ValueError("Invalid owner frequency")
    phase="desktop-return-arm" if returning else "phone-host" if phone else "desktop-on-air" if live else "desktop-owner"
    tag=hmac.digest(secret,f"PhoneBridge files v1\nble/{phase}/{slot}/{frequency}".encode(),hashlib.sha256)[:8]
    return ((0xe000 if returning else 0xc000 if phone else 0xa000 if live else 0x8000) | frequency).to_bytes(2,"big")+tag

def announce_owner(secret,frequency,slot,live=False,phone=False,returning=False):
    marker=Path(os.environ['XDG_RUNTIME_DIR'])/'phonebridge/owner-announcement'
    data=owner_announcement(secret,frequency,slot,live,phone,returning)
    temp=marker.with_suffix(".tmp");temp.write_text(str(time.monotonic()+(5 if live else 19))+" "+data.hex());temp.replace(marker)
    return data

def group_frequency(iface):
    match=re.search(r"^\s*channel \d+ \((\d+) MHz\)",command("iw","dev",iface,"info",check=False),re.M)
    return int(match[1]) if match and 2412<=int(match[1])<=7125 else 0

def saved_secret(ident):
    with sqlite3.connect((STATE/"bridge.sqlite").as_uri()+"?mode=ro",uri=True) as db:
        rows=db.execute("SELECT secret FROM share_discovery d JOIN config c ON c.k='shareProfile/'||d.pub WHERE c.v=?",(ident,)).fetchall()
    return base64.urlsafe_b64decode(rows[0][0]+"=") if len(rows)==1 else None

def supports_second_station(iface):
    # Some radios support a station plus a P2P role but only one managed station.
    # Keep the normal interface on its current connection and use the PC as group owner there.
    try:
        phy = (Path("/sys/class/net") / iface.removeprefix("p2p-dev-") / "phy80211/name").read_text().strip()
    except OSError:
        return True
    if not re.fullmatch(r"phy[0-9]+", phy):
        return True
    limits = [int(limit) for modes, limit in re.findall(r"#\{([^}]+)\}\s*<=\s*(\d+)", command("iw", "phy", phy, "info", check=False))
              if "managed" in (mode.strip() for mode in modes.split(","))]
    return not limits or max(limits) >= 2


def idle_station_session(iface, ident, take_radio=False):
    """Use a free station, or lend it to the paired phone for an explicit Files session."""
    station = iface.removeprefix("p2p-dev-")
    import select
    def current():
        return command("nmcli", "-g", "GENERAL.CON-UUID", "device", "show", station)
    def released():
        return take_radio and bool(select.select([sys.stdin], [], [], 0)[0])
    previous = current()
    if not take_radio and command("nmcli", "-g", "GENERAL.STATE", "device", "show", station).split()[0] != "30":
        return False
    if previous not in ("", "--") and str(uuid.UUID(previous)) != previous: return False
    secret = saved_secret(ident)
    if secret is None: return False
    from gi.repository import Gio, GLib
    group = owner_credentials(secret, phone=True)
    v = GLib.Variant
    bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
    def call(method, params):
        return bus.call_sync(NM, "/org/freedesktop/NetworkManager", NM, method, params,
                             None, Gio.DBusCallFlags.NONE, 8000, None).unpack()
    def invite():
        announce_owner(secret, 0, int(time.time())//10, phone=True)
    # Wait for this paired phone's P2P group to appear before taking the idle interface.
    until = time.monotonic() + 30
    while time.monotonic() < until:
        invite()
        if released() or current() != previous: return False
        visible = command("nmcli", "--escape", "no", "-g", "SSID", "dev", "wifi", "list",
                          "ifname", station, "--rescan", "yes", check=False, timeout=12)
        if group["ssid"] in visible.splitlines(): break
        time.sleep(1)
    else: return False
    profile = str(uuid.uuid4())
    settings = {
        "connection": {"id": v("s", "PhoneBridge paired Wi-Fi Direct"), "uuid": v("s", profile),
                       "type": v("s", "802-11-wireless"), "interface-name": v("s", station),
                       "autoconnect": v("b", False), "permissions": v("as", ["user:"+getpass.getuser()+":"])},
        "802-11-wireless": {"ssid": v("ay", group["ssid"].encode()), "mode": v("s", "infrastructure")},
        "802-11-wireless-security": {"key-mgmt": v("s", "wpa-psk"), "psk": v("s", group["passphrase"])},
        "ipv4": {"method": v("s", "manual"), "never-default": v("b", True),
                 "address-data": v("aa{sv}", [{"address": v("s", "192.168.49.250"), "prefix": v("u", 32)}]),
                 "route-data": v("aa{sv}", [{"dest": v("s", "192.168.49.1"), "prefix": v("u", 32)}])},
        "ipv6": {"method": v("s", "disabled")}}
    device = call("GetDeviceByIpIface", v("(s)", (station,)))[0]
    # The in-memory connection disappears on disconnect or loss of this exact D-Bus client.
    options = {"persist": v("s", "volatile"), "bind-activation": v("s", "dbus-client")}
    if released() or current() != previous: return False
    active = None
    try:
        _, active, _ = call("AddAndActivateConnection2", v("(a{sa{sv}}ooa{sv})", (settings, device, "/", options)))
        until = time.monotonic()+38
        connected = False
        while not released():
            invite()
            connection = current()
            if connection not in ("", "--", profile, previous): break
            if connection == profile and command("nmcli", "-g", "GENERAL.STATE", "device", "show", station).split()[0] == "100":
                connected = True
            elif connected or time.monotonic() >= until: break
            time.sleep(2)
        return connected
    finally:
        if active:
            try: call("DeactivateConnection", v("(o)", (active,)))
            except GLib.Error: pass
        if take_radio and previous not in ("", "--") and current() in ("", "--", profile):
            command("nmcli", "--wait", "25", "connection", "up", "uuid", previous, "ifname", station, timeout=30)


def phone_owner_enabled(ident):
    try:return (STATE/"p2p-phone-owner").read_text().strip()==ident
    except OSError:return False

def phone_owner_session(iface,ident):
    endpoint=Path("/run/phonebridge-client-"+str(os.getuid())+".sock")
    if not endpoint.is_socket():return False
    secret=saved_secret(ident)
    if secret is None:return False
    import select
    mhz=group_frequency(iface.removeprefix("p2p-dev-"))
    try:
        with socket.socket(socket.AF_UNIX) as conn:
            conn.settimeout(4);conn.connect(str(endpoint))
            conn.sendall(json.dumps(owner_credentials(secret,phone=True)).encode()+b"\n")
            until=time.monotonic()+52
            while time.monotonic()<until:
                announce_owner(secret,mhz,int(time.time())//10,phone=True)
                if select.select([conn],[],[],2)[0]:break
            else:return False
            with conn.makefile("rb") as stream:
                if stream.readline(32)!=b"READY\n":return False
                # The station now has its direct address. Wake a handset that was
                # backing off its TLS connection while the workstation was absent.
                announce_owner(secret,mhz,int(time.time())//10,phone=True)
                conn.settimeout(None);stream.read(1)
            return True
    except (OSError,ValueError,sqlite3.Error):return False

def phone_owner_visible(iface,ident):
    """Invite the saved phone on BLE, then look only for its private group name.

    A screen-off phone may still scan BLE while its return advertisements do not
    reach BlueZ. Do not start a dedicated station for every absent phone.
    """
    secret=saved_secret(ident)
    if secret is None:return False
    station=iface.removeprefix("p2p-dev-")
    mhz=group_frequency(station);ssid=owner_credentials(secret,phone=True)["ssid"]
    announce_owner(secret,mhz,int(time.time())//10,phone=True)
    for mode in ("no","yes","yes"):
        if mode=="yes":time.sleep(2)
        if ssid in command("nmcli","--escape","no","-g","SSID","dev","wifi","list","ifname",station,"--rescan",mode,check=False,timeout=14).splitlines():
            return True
    return False

def wait_owner_ack(secret,frequency):
    # Announce the next join window before requesting an NM group. The Android
    # peer remains discoverable while the desktop prepares its owner interface.
    now=time.time();slot=int((now+17)//10)
    announced=announce_owner(secret,frequency,slot)
    expected=(b"\x05\x00"+hmac.digest(secret,b"PhoneBridge files v1\nble/desktop-owner-ack/"+
        base64.urlsafe_b64encode(announced).rstrip(b"="),hashlib.sha256)[:8]).hex()
    until=time.monotonic()+max(0,slot*10-now); marker=Path(os.environ['XDG_RUNTIME_DIR'])/'phonebridge/owner-ack'
    while time.monotonic()<until:
        try:
            if hmac.compare_digest(marker.read_text(),expected) and 0<=time.time()-marker.stat().st_mtime<3:
                time.sleep(max(0,until-time.monotonic()))
                return True
        except OSError:pass
        time.sleep(.15)
    return False

def owner_session(ident, managed_peer=None, frequency=0, announce=False):
    """None means an older setup needs WPS. False means the paired owner helper refused."""
    endpoint=Path("/run/phonebridge-p2p-"+str(os.getuid())+".sock")
    if not endpoint.is_socket():return None
    try:
        # Only a successfully authenticated phone can own a profile mapping.
        secret=saved_secret(ident)
        if secret is None:return None
        credentials=owner_credentials(secret)
        if managed_peer:credentials["managedPeer"]=managed_peer
        with socket.socket(socket.AF_UNIX) as conn:
            conn.settimeout(16);conn.connect(str(endpoint))
            conn.sendall(json.dumps(credentials).encode()+b"\n")
            with conn.makefile("rb") as stream:
                if stream.readline(32)!=b"READY\n":return False
                if managed_peer or announce:
                    import select
                    # Several scan cycles may elapse before Android sees a new radio.
                    # Advertise the actual operating channel throughout association.
                    until = time.monotonic() + 40
                    while time.monotonic() < until:
                        report = command("iw", "dev", check=False)
                        blocks = re.split(r"(?m)^\s*Interface ", report)[1:]
                        group = next((b for b in blocks if re.search(r"(?m)^\s*type P2P-GO$", b)
                                      and ("ssid " + credentials["ssid"]) in b), "")
                        channel = re.search(r"channel \d+ \((\d+) MHz\)", group)
                        announce_owner(secret, int(channel[1]) if channel else frequency, int(time.time()) // 10, True)
                        if select.select([conn], [], [], 2)[0]: return True
                conn.settimeout(None)
                stream.read(1)   # keep the owner lease until the last station leaves
        return True
    except (OSError,ValueError,sqlite3.Error):return False

def managed_owner(iface,address,ident,returning=False):
    # Arm the profile first so NetworkManager accepts the group-start event.
    # No private DHCP service, Wi-Fi reset, or desktop/phone pairing dialog.
    if not (Path("/run/phonebridge-p2p-"+str(os.getuid())+".sock")).is_socket():return False
    if ident not in command("nmcli","-g","UUID","connection","show").splitlines():return False
    secret=saved_secret(ident)
    if secret is None:return False
    scan(iface,0,20)  # cache the exact P2P peer before its credentialed join stops discovery
    frequency=group_frequency(iface.removeprefix("p2p-dev-"))
    if returning:
        # Arm Android before NetworkManager opens its association window.
        # Discover and cache the enrolled P2P device while the handset is still advertising it.
        print("Preparing saved phone return",file=sys.stderr,flush=True)
        slot=int((time.time()+19)//10)
        # The daemon already authenticated the handset's fresh return-ready beacon.
        # Keep the same appointment even when BlueZ coalesces its acknowledgment.
        announce_owner(secret,frequency,slot,returning=True)
        time.sleep(max(0,slot*10-time.time()))
    elif not wait_owner_ack(secret,frequency):return False
    nm=subprocess.Popen(["nmcli","--wait","52","connection","up","uuid",ident,"ifname",iface],
                        stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    try:
        deadline=time.monotonic()+22
        while time.monotonic()<deadline and nm.poll() is None:
            if (command("nmcli","-g","GENERAL.CON-UUID","device","show",iface)==ident and
                command("nmcli","-g","GENERAL.STATE","device","show",iface).split()[0]=="50"):
                return owner_session(ident,address,frequency) is True
            time.sleep(.15)
        return False
    finally:
        if nm.poll() is None:
            try:nm.wait(timeout=1)
            except subprocess.TimeoutExpired:nm.terminate();nm.wait(timeout=3)

def connect(iface, address, *, discover=False, requested=False, provisioned=False):
    if not MAC.fullmatch(address):
        raise ValueError("Choose a phone by its Wi-Fi Direct device address")
    ident = profile_id(iface, address)
    with adapter_lock(iface):
        if prepare(iface, ident): return
        prefer_phone = phone_owner_enabled(ident)
        needs_pc_owner = prefer_phone and not supports_second_station(iface)
        if needs_pc_owner and (requested or provisioned or discover) and idle_station_session(iface, ident):
            return
        if (provisioned or requested or discover) and prefer_phone and not needs_pc_owner and (Path("/run/phonebridge-client-"+str(os.getuid())+".sock")).is_socket():
            # Only the selected, enrolled phone is permitted to host. Never borrow the primary WLAN.
            if provisioned or requested or phone_owner_visible(iface,ident):phone_owner_session(iface,ident)
            return
        if discover and not any(any(p["address"] == address.upper() for p in scan(iface,3,12)) for _ in range(3)):
            raise ValueError("The saved phone was not found. Open Companion on the phone and check Wi-Fi Direct.")
        if command("nmcli","-g","GENERAL.NM-MANAGED","device","show",iface,check=False)=="yes":
            # NetworkManager tears down supplicant groups it did not initiate. Scan
            # while idle; only invite on a user action or the saved phone's readiness signal.
            if needs_pc_owner and (provisioned or requested):
                # On radios with a single managed station the dedicated P2P GO can
                # run independently. Let the phone discover it for a full scan cycle.
                if owner_session(ident, frequency=group_frequency(iface.removeprefix("p2p-dev-")), announce=True) is True:
                    return
            if provisioned or (needs_pc_owner and requested):
                # The authenticated phone has already started a credentialed join;
                # WPS is a separate smartphone negotiation, tried on a later window.
                managed_owner(iface,address,ident)
            elif not discover or requested:
                try:activate(iface,address,ident)
                except PhoneOwnsGroup:
                    if prepare(iface,ident):return
                    if not any(p["address"]==address.upper() for p in scan(iface,3,12)):raise ValueError("The saved phone left Wi-Fi Direct discovery.")
                    activate(iface,address,ident)
            return
        owner=owner_session(ident)
        if owner is True:return
        if owner is False and discover:
            # A refused owner lease must not turn every unattended retry into a
            # system invitation on the phone. The explicit chooser can still use WPS.
            raise ValueError("The saved Wi-Fi Direct group is busy. Open the Wi-Fi Direct chooser to connect manually.")
        activate(iface,address,ident)

def activate(iface,address,ident):
    for route in json.loads(command("ip","-j","-4","route","show")):
        dest=route.get("dst","default")
        if dest=="default" or not ipaddress.ip_network(dest,strict=False).overlaps(SUBNET):continue
        raise ValueError("Another network already uses the PhoneBridge group subnet")
    if ident not in command("nmcli","-g","UUID","connection","show").splitlines():
        command("nmcli","connection","add","type","wifi-p2p","ifname",iface,"con-name",PROFILE,
                "connection.uuid",ident,"connection.permissions","user:"+getpass.getuser(),
                "connection.autoconnect","no","wifi-p2p.peer",address,"wifi-p2p.wps-method","pbc",
                "ipv4.method","shared","ipv4.addresses","10.77.42.1/29","ipv4.never-default","yes",
                "ipv4.shared-dhcp-range","10.77.42.2,10.77.42.6","ipv6.method","disabled")
    command("nmcli","--wait","55","connection","up","uuid",ident,"ifname",iface)
    state = group_state(iface, ident)
    if state == "client":
        raise PhoneOwnsGroup("The phone became group owner. PhoneBridge will retry with the PC as owner.")
    if state != "ready": raise ValueError("The desktop Wi-Fi Direct address is not ready yet.")
    (STATE/"p2p-profile").write_text(ident+"\n")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=("scan","choose","connect","mount-station","resume","resume-selected","resume-requested","resume-provisioned","resume-return","prefer-phone-owner","prefer-desktop-owner"))
    parser.add_argument("address",nargs="?")
    args = parser.parse_args()
    iface = p2p_device()
    if args.action == "mount-station":
        import signal
        def stopped(*unused): raise SystemExit(0)
        signal.signal(signal.SIGTERM, stopped)
        ident, _ = saved_peer(iface, args.address)
        import select
        with adapter_lock(iface):
            station = iface.removeprefix("p2p-dev-")
            previous = command("nmcli", "-g", "GENERAL.CON-UUID", "device", "show", station)
            established = False
            while not select.select([sys.stdin], [], [], 0)[0]:
                current = command("nmcli", "-g", "GENERAL.CON-UUID", "device", "show", station)
                if current not in ("", "--", previous): break
                if idle_station_session(iface, ident, take_radio=True):
                    established = True
                elif not established:
                    if select.select([sys.stdin], [], [], 0)[0]: break
                    raise ValueError("The paired phone’s Wi-Fi Direct group was unavailable.")
                if select.select([sys.stdin], [], [], 2)[0]: break
        return
    if args.action in ("prefer-phone-owner","prefer-desktop-owner"):
        ident,_=saved_peer(iface,args.address)
        marker=STATE/"p2p-phone-owner"
        if args.action=="prefer-phone-owner":
            if saved_secret(ident) is None or not Path("/run/phonebridge-client-"+str(os.getuid())+".sock").is_socket():
                raise ValueError("Install the dedicated phone station and pair the device first")
            marker.write_text(ident+"\n")
        elif phone_owner_enabled(ident):marker.unlink()
        return
    if args.action=="resume-return":
        ident,peer=saved_peer(iface,args.address)
        with adapter_lock(iface):
            if not prepare(iface,ident) and not managed_owner(iface,peer,ident,returning=True):
                raise ValueError("The saved phone did not complete the return handshake")
        return
    if args.action in ("resume-selected","resume-requested","resume-provisioned"):
        _, peer = saved_peer(iface,args.address)
        connect(iface,peer,discover=args.action=="resume-selected",requested=args.action=="resume-requested",provisioned=args.action=="resume-provisioned")
        return
    if args.action=="resume":
        saved=STATE/"p2p-profile"
        if saved.is_file():
            _, peer = saved_peer(iface,saved.read_text().strip())
            connect(iface,peer,discover=True)
        return
    if args.action=="scan":
        print(json.dumps(scan(iface)))
        return
    address = args.address if args.action=="connect" else choose_peer(iface)
    if address:
        with migration() as completed:
            connect(iface,address)
            completed.append(True)

def choose_peer(iface):
    found=scan(iface)
    if not found: raise ValueError("Tap Find nearby desktops in Companion, then search again.")
    options=[field for peer in found for field in (peer["address"],peer["name"])]
    chosen=command("zenity","--list","--title=Connect a phone over Wi-Fi Direct","--column=Address","--column=Phone",
                   "--hide-column=1","--print-column=1","--",*options,check=False,timeout=None)
    return chosen if chosen in {peer["address"] for peer in found} else None

if __name__=="__main__":
    try: main()
    except Exception as error:
        message = str(error) if isinstance(error,(ValueError,RuntimeError)) else "Wi-Fi Direct is unavailable. Check the Wi-Fi adapter and try again."
        if sys.argv[1:2]==["choose"]:
            subprocess.run(["zenity","--error","--no-markup","--title=Wi-Fi Direct","--text",message],check=False)
        print(message,file=sys.stderr)
        sys.exit(1)
