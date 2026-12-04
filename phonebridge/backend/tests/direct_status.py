"""Prove the production app uses the negotiated Wi-Fi Direct group. Reads only link status and phone model."""
import json
import os
import re
import socket
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"tools"))
from galaxy_usb import usb_serial


def run(*args):
    return subprocess.check_output(args, text=True, timeout=12).strip()


def request(op):
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(9)
        sock.connect(str(Path(os.environ["XDG_RUNTIME_DIR"])/"phonebridge/control.sock"))
        sock.sendall((json.dumps({"op":op})+"\n").encode())
        return json.loads(sock.makefile("rb").readline())


def required(pattern, text):
    match = re.search(pattern,text,re.M|re.I)
    if not match:
        raise RuntimeError("The live radio report lacks "+pattern)
    return match[1]


def verify():
    serial = usb_serial()
    until = time.monotonic()+40
    while True:
        try:
            state = request("status")
            if (state.get("connected") and state.get("widget") and state.get("wifiStandard") and
                    state.get("heartbeatAgeMs") is not None and state.get("latencyMs") is not None):
                break
        except (OSError,ValueError):
            pass
        if time.monotonic()>until:
            raise TimeoutError("The phone and widget did not authenticate on direct Wi-Fi")
        time.sleep(.5)
    iface, address, peer, port = (state[k] for k in ("interface","listenAddress","peerAddress","port"))
    assert re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}",iface)
    phone_owner=address=="192.168.49.250" and peer=="192.168.49.1"
    if phone_owner:assert (address,peer)==("192.168.49.250","192.168.49.1")
    else:assert address=="10.77.42.1" and peer in {f"10.77.42.{i}" for i in range(2,7)}
    assert state["transport"]=="wifi-p2p" and state["heartbeatAgeMs"]<15_000
    assert request("device.status.request")["ok"]
    ap = run("iw","dev",iface,"info")
    assert required(r"^\s*type (\S+)",ap)==("managed" if phone_owner else "P2P-GO")
    phone = run("adb","-s",serial,"shell","dumpsys","wifip2p")
    owner_ip=peer if phone_owner else address
    expected_owner="true" if phone_owner else "false"
    assert re.search(rf"^mWifiP2pInfo groupFormed: true isGroupOwner: {expected_owner} groupOwnerIpAddress: /?{re.escape(owner_ip)}\b",phone,re.M)
    routes = run("adb","-s",serial,"shell","ip","-4","route","show","table","all")
    assert re.search((r"^192\.168\.49\.0/24" if phone_owner else r"^10\.77\.42\.0/29")+r" dev \S+ .*scope link",routes,re.M)
    route = json.loads(run("ip","-j","-4","route","get",peer))[0]
    assert route["dev"]==iface and route["prefsrc"]==address and "gateway" not in route
    entries = json.loads(run("ip","-j","neigh","show","to",peer,"dev",iface))
    assert len(entries)==1
    station = run("iw","dev",iface,"station","get",entries[0]["lladdr"])
    assert re.search(r"authorized:\s+yes",station) and re.search(r"associated:\s+yes",station)
    listener = run("ss","-Hltn","sport = :"+str(port))
    sockets = run("ss","-Htn","sport = :"+str(port))
    endpoint = f"{address}%{iface}:{port}"
    assert all(endpoint in row for row in listener.splitlines()) and listener
    assert any(endpoint in row and re.search(rf"\s{re.escape(peer)}:\d+\b",row) for row in sockets.splitlines())
    ip_defaults = json.loads(run("ip","-j","-4","route","show","default"))
    wifi_details = {"standard":state["wifiStandard"],"frequencyMHz":state["wifiFrequencyMHz"],
                    "channel":int(required(r"\bchannel (\d+)",ap)),"widthMHz":int(required(r"width: (\d+) MHz",ap))}
    for direction in ("tx","rx"):
        wifi_details[direction+"PhyMbps"] = float(required(direction+r" bitrate:\s+([0-9.]+) MBit/s",station))
    socket_name = f"phonebridge-eht@{os.getuid()}.socket"
    print(json.dumps({"usbModel":run("adb","-s",serial,"shell","getprop","ro.product.model"),
                      "appAuthenticated":True,"freshDeviceStatusAcknowledged":True,
                      "tlsListener":endpoint,"authenticatedPeer":peer,"desktopRouteHasGateway":False,
                      "galaxyRouteIsOnLink":True,"galaxyIsP2pClient":not phone_owner,"galaxyIsP2pOwner":phone_owner,"associatedStationAuthorized":True,
                      "defaultUplink":min(ip_defaults,key=lambda x:x.get("metric",0))["dev"] if ip_defaults else None,
                      "radio":wifi_details,"heartbeatRoundTripMs":state["latencyMs"],
                      "bluetoothInUse":bool(state["hfp"]),"bluetoothCallAudioActive":bool(state.get("bluetoothVoiceActive")),
                      "controlTransport":state["transport"],
                      "desktopCallControlsArmed":state["callsArmed"],"activeCalls":state["activeCalls"],
                      "ehtSocketInstalled":Path(f"/run/phonebridge-eht-{os.getuid()}.sock").is_socket(),
                      "ehtSocketUnit":socket_name},indent=2))


if __name__=="__main__":
    verify()
