"""Socket-activated Wi-Fi 7 AP helper. Install root-owned through install-eht.fish."""
import json
import os
import re
import signal
import socket
import subprocess
import sys
import time
import uuid
from pathlib import Path

from direct_ap import HOST, SUBNET, cli, radio_plans


def hostap_config(profile, iface, plan, country, control):
    if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}", iface) or not re.fullmatch(r"[A-Z]{2}", country):
        raise ValueError("Invalid radio interface or regulatory country")
    ssid, password = profile["ssid"], profile["passphrase"]
    if not re.fullmatch(r"PhoneBridge-[0-9A-F]{6}",ssid) or not re.fullmatch(r"[a-zA-Z0-9_-]{20,63}",password):
        raise ValueError("Unexpected access-point credential format")
    band, channel, width = plan
    if band not in ("6GHz","a") or width not in (20,80):
        raise ValueError("Unsupported EHT channel plan")
    settings = ["driver=nl80211",f"interface={iface}",f"ctrl_interface={control}",f"country_code={country}",
                f"ssid={ssid}","hw_mode=a",f"channel={int(channel)}","wmm_enabled=1","ap_isolate=1",
                "ieee80211d=1","ieee80211ax=1","ieee80211be=1","wpa=2","wpa_key_mgmt=SAE",
                "sae_pwe=1","ieee80211w=2","rsn_pairwise=CCMP",f"wpa_passphrase={password}"]
    seg0 = channel + (2 if band == "6GHz" else 6) if width == 80 else channel
    if band == "6GHz":
        settings.append(f"op_class={133 if width == 80 else 131}")
    else:
        settings.extend(["ieee80211n=1","ieee80211ac=1"])
        if width == 80:
            settings.extend(["ht_capab=[HT40+]", "vht_oper_chwidth=1",f"vht_oper_centr_freq_seg0_idx={seg0}"])
    for prefix in ("he","eht"):
        settings.extend([f"{prefix}_oper_chwidth={int(width == 80)}",f"{prefix}_oper_centr_freq_seg0_idx={seg0}"])
    return "\n".join(settings)+"\n"


def regulatory_country(phy, text):
    # Self-managed devices may have a separate regulatory domain from the global one.
    parts = re.split(r"^(global|phy#\d+)[^\n]*\n", text, flags=re.M)
    domains = dict(zip(parts[1::2],parts[2::2]))
    for key in ("phy#"+phy.removeprefix("phy"), "global"):
        m = re.search(r"^country ([A-Z]{2}):",domains.get(key,""),re.M)
        if m:
            return m[1]
    raise ValueError("A local regulatory country is required for this access point")


def stop(process):
    if process and process.poll() is None:
        process.terminate()
        try:
            process.wait(3)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def respond(conn, result):
    with conn:
        try:
            conn.sendall((json.dumps(result)+"\n").encode())
        except OSError:
            pass


def requested(conn):
    conn.settimeout(3)
    with conn.makefile("rb") as reader:
        return reader.readline(25).decode("ascii").strip()


def serve(listener, profile, runtime):
    client,_ = listener.accept()
    iface = requested(client)
    if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}",iface):
        respond(client,None)
        return
    phy_path = Path("/sys/class/net")/iface/"phy80211"
    if not phy_path.exists():
        respond(client,None)
        return
    phy = phy_path.resolve().name
    plans = radio_plans(cli("iw","phy",phy,"info"),eht_only=True)
    active = cli("nmcli","-g","GENERAL.CON-UUID","device","show",iface)
    allowed = {"","--",str(uuid.UUID(profile["uuid"])),profile.get("previous","")}
    routes = json.loads(cli("ip","-j","-4","route","show"))
    if not plans or active not in allowed or any(
        route.get("dev")==iface and route.get("dst")=="default" for route in routes
    ):
        respond(client,None)
        return
    country = regulatory_country(phy,cli("iw","reg","get"))
    control = runtime/"ctrl"
    config_path = runtime/"access-point.conf"
    ap = dhcp = borrower = None
    changed = False
    try:
        # Relinquish this one Wi-Fi interface only. Ethernet and other devices retain their managers.
        cli("nmcli","device","set",iface,"managed","no")
        changed = True
        for plan in plans:
            config_path.write_text(hostap_config(profile,iface,plan,country,control))
            ap = subprocess.Popen(["hostapd",str(config_path)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
            deadline = time.monotonic()+7
            while ap.poll() is None and time.monotonic()<deadline:
                status = cli("hostapd_cli","-p",str(control),"-i",iface,"status",check=False)
                if "state=ENABLED" in status.splitlines() and "ieee80211be=1" in status.splitlines():
                    break
                time.sleep(.2)
            else:
                stop(ap)
                continue
            break
        else:
            raise RuntimeError("The driver could not start a Wi-Fi 7 AP on its legal channels")
        cli("ip","address","replace",f"{HOST}/{SUBNET.prefixlen}","dev",iface)
        dhcp = subprocess.Popen(["dnsmasq","--keep-in-foreground","--conf-file=/dev/null","--port=0","--no-hosts","--pid-file=",
                                 f"--interface={iface}","--bind-interfaces","--dhcp-authoritative",
                                 f"--dhcp-range={SUBNET[2]},{SUBNET[-2]},{SUBNET.netmask},8h",
                                 "--dhcp-option=3","--dhcp-option=6","--leasefile-ro"],
                                stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        time.sleep(.3)
        if dhcp.poll() is not None:
            raise RuntimeError("The direct DHCP server could not start")
        respond(client,plan)
        listener.settimeout(1)
        while ap.poll() is None and dhcp.poll() is None:
            try:
                conn,_ = listener.accept()
            except TimeoutError:
                continue
            try:
                request = requested(conn)
                if request=="release "+iface:
                    borrower=conn
                    break
                respond(conn,plan if request==iface else None)
            except (OSError,ValueError):
                conn.close()
    finally:
        stop(dhcp)
        stop(ap)
        config_path.unlink(missing_ok=True)
        if changed:
            cli("ip","address","del",f"{HOST}/{SUBNET.prefixlen}","dev",iface,check=False)
            cli("nmcli","device","set",iface,"managed","yes",check=False)
            if borrower is None:
                cli("nmcli","--wait","10","connection","up","uuid",profile["uuid"],"ifname",iface,check=False)
        if borrower is not None:
            respond(borrower,"released")
        client.close()


if __name__=="__main__":
    os.umask(0o077)
    signal.signal(signal.SIGTERM,lambda *_: sys.exit(0))
    uid = str(int(sys.argv[1]))
    profile = json.loads(Path("/etc/phonebridge-eht",uid+".json").read_text())
    if int(os.environ.get("LISTEN_PID","0"))!=os.getpid() or os.environ.get("LISTEN_FDS")!="1":
        sys.exit("Start this service through its systemd socket")
    with socket.socket(fileno=3) as listener:
        serve(listener,profile,Path(os.environ["RUNTIME_DIRECTORY"]))
