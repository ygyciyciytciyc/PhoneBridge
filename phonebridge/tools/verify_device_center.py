#!/usr/bin/env python3
"""Temporarily add the S24 FE sharing client to the S26's live desktop group."""
import json
import os
import socket
import subprocess
import time
import uuid
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from verify_background_files import APP, usb


def ipc(op, **payload):
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(10)
        client.connect(str(Path(os.environ["XDG_RUNTIME_DIR"]) / "phonebridge/control.sock"))
        client.sendall(json.dumps({"op": op, "payload": payload}).encode() + b"\n")
        return json.loads(client.makefile("rb").readline())


def devices():
    return ipc("device.list")["devices"]


def running_group():
    # Android sends capabilities and SIM information after authenticating the link.
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        original = devices()
        primary = next((row for row in original if row.get("model") == "SM-S948B"
                        and row["connected"] and row["selected"] and row.get("canDial")
                        and row.get("sim") and isinstance(row.get("battery"), int)), None)
        if primary:
            assert ipc("status")["activeCalls"] == 0
            assert not any(row["label"] == "SM-S721B" for row in original), "S24 FE is already paired"
            invitation = ipc("invite")["url"]
            if {"group", "passphrase"} <= parse_qs(urlsplit(invitation).query).keys():
                return primary, original, invitation
            time.sleep(3)
        else:
            time.sleep(0.5)
    raise RuntimeError("A selected, call-capable S26 on a joinable desktop-owned Wi-Fi Direct group is required")


def main():
    serial, package = usb()["s24"]
    tag = "PBgroup" + uuid.uuid4().hex[:12]
    primary, original, invitation = running_group()
    existing = {row["id"] for row in original}

    def adb(*args, **kwargs):
        return subprocess.check_output(["adb", "-s", serial, *args], timeout=12, **kwargs)

    def added_phone(roster):
        return next((d for d in roster if d["id"] not in existing and d["label"] == "SM-S721B"), None)

    # Deliver the exact QR contents without printing them or placing secrets in argv.
    adb("shell", "-T", f"run-as {package} sh -c 'umask 077; cat > cache/{tag}.invite'", input=invitation.encode())
    process = subprocess.Popen([
        "adb", "-s", serial, "shell", "am", "instrument", "-w", "-e", "class",
        APP + ".share.DesktopRosterDeviceTest#joinRunningDesktopGroup", "-e", "rosterFixture", tag,
        package + ".test/androidx.test.runner.AndroidJUnitRunner",
    ], stdout=subprocess.PIPE, text=True)
    try:
        deadline = time.monotonic() + 105
        while time.monotonic() < deadline and process.poll() is None:
            roster = devices()
            secondary = added_phone(roster)
            if secondary and secondary["connected"] and isinstance(secondary.get("battery"), int):
                break
            time.sleep(0.4)
        else:
            raise RuntimeError("The physical S24 FE did not appear with battery telemetry")

        assert next(d for d in roster if d["id"] == primary["id"])["connected"]
        assert ipc("status")["connectedDevices"] >= 2
        for phone in (primary, secondary):
            assert ipc("device.status.request", deviceId=phone["id"])["ok"]
            print(phone["model"], "Wi-Fi Direct", f'{phone["battery"]}%', "charging", phone.get("charging"),
                  "acknowledged", flush=True)
        for line in primary["sim"]:
            assert ipc("call.validateDial", deviceId=primary["id"], simId=str(line["id"]), number="+12025550123")["ok"]
            print("S26 SIM slot", int(line["slot"]) + 1, "validated without placing a call.", flush=True)
        invalid = ipc("call.validateDial", deviceId=primary["id"], simId="99999999", number="+12025550123")
        assert invalid["reason"] == "selected-sim-unavailable"
        print("Unavailable SIM rejected.", flush=True)

        assert ipc("device.policy", id=secondary["id"], audio=False, notifications=False)["ok"]
        assert ipc("device.select", id=secondary["id"])["ok"]
        roster = devices()
        selected = next(d for d in roster if d["selected"])
        assert selected["id"] == secondary["id"] and selected["policy"] == {"audio": False, "notifications": False}
        assert next(d for d in roster if d["id"] == primary["id"])["policy"] == primary["policy"]
        assert ipc("device.select", id=primary["id"])["ok"]
        print("Selected both physical devices and verified independent policies.", flush=True)
    finally:
        adb("shell", "run-as", package, "touch", f"cache/{tag}.finish")
        output = process.communicate(timeout=115)[0]
        secondary = added_phone(devices())
        if secondary:
            assert ipc("device.forget", id=secondary["id"])["ok"]
        adb("shell", "run-as", package, "rm", "-f", f"cache/{tag}.invite", f"cache/{tag}.finish")
        if "OK (1 test)" not in output:
            raise RuntimeError(output[-2400:])
    assert {row["id"] for row in devices()} == existing
    assert ipc("device.status.request", deviceId=primary["id"])["ok"]
    print("Released the S24 FE's temporary group, removed its enrollment and confirmed the S26 still answers.", flush=True)


if __name__ == "__main__":
    main()
