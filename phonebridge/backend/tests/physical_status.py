"""Read the installed companion's status and obtain a fresh phone ACK without any call controls."""

import json
import os
import socket
import subprocess as sp
import sys
import time
from pathlib import Path

sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"tools"))
from galaxy_usb import usb_serial

root = Path(os.environ["XDG_RUNTIME_DIR"]) / "phonebridge/control.sock"


def request(op):
    with socket.socket(socket.AF_UNIX) as s:
        s.settimeout(8)
        s.connect(str(root))
        s.sendall((json.dumps({"op": op}) + "\n").encode())
        return json.loads(s.makefile("rb").readline())


serial = usb_serial()
deadline = time.monotonic() + 35
while time.monotonic() < deadline:
    state = request("status")
    if (
        state.get("connected")
        and state.get("widget")
        and state.get("heartbeatAgeMs") is not None
    ):
        break
    time.sleep(0.5)
assert (
    state["backend"] == "cachyos-companiond"
    and state["phone"] == "SM-S948B"
    and state["connected"]
    and state["widget"]
)
assert state["activeCalls"] == 0 and state["callsArmed"] is False
assert request("device.status.request")["ok"]
settings = request("backend.get_capabilities")["desktop"]
output = {
    "desktop": state,
    "inputDetected": settings["input"],
    "outputDetected": settings["output"],
    "sessionAwake": settings["awake"],
    "sessionUnlocked": settings["unlocked"],
    "pearApi": request("pear.status"),
    "deviceStatusAcknowledged": True,
    "unitEnabled": sp.check_output(
        ["systemctl", "--user", "is-enabled", "phonebridge.service"], text=True
    ).strip(),
    "nativeRestarts": sp.check_output(
        [
            "systemctl",
            "--user",
            "show",
            "phonebridge.service",
            "--property=NRestarts",
            "--value",
        ],
        text=True,
    ).strip(),
    "usbModel": sp.check_output(
        ["adb", "-s", serial, "shell", "getprop", "ro.product.model"], text=True
    ).strip(),
    "api": sp.check_output(
        ["adb", "-s", serial, "shell", "getprop", "ro.build.version.sdk"], text=True
    ).strip(),
    "defaultDialer": sp.check_output(
        [
            "adb",
            "-s",
            serial,
            "shell",
            "cmd",
            "role",
            "get-role-holders",
            "--user",
            "0",
            "android.app.role.DIALER",
        ],
        text=True,
    ).strip(),
}
print(json.dumps(output, indent=2))
