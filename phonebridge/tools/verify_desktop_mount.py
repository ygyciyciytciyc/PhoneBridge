"""Use the real Files mount against the physical Galaxy's signed, generated SAF fixture."""
import argparse
import errno
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess as sp
import sys
import tempfile
import time
import uuid

from galaxy_usb import usb_serial


def ctl(op, **payload):
    result = sp.run(["companionctl", op, json.dumps(payload)], capture_output=True, text=True, timeout=20)
    return json.loads(result.stdout)


def wait_until(check, seconds, description):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = check()
        if value:
            return value
        time.sleep(.4)
    raise TimeoutError(description)


def active_networks():
    devices = sp.check_output(["nmcli", "-t", "-f", "DEVICE,TYPE,STATE", "device"], text=True)
    result = {}
    for row in devices.splitlines():
        device, kind, state = row.split(":", 2)
        if kind in ("wifi", "ethernet") and state == "connected":
            result[device] = sp.check_output(["nmcli", "-g", "GENERAL.CON-UUID", "device", "show", device], text=True).strip()
    return result


def verify_reconnect(path, interface, original):
    before = ctl("files.mount.status")
    connection = sp.check_output(["nmcli", "-g", "GENERAL.CONNECTION", "device", "show", interface], text=True).strip()
    assert before["usingRadio"] and before["online"] and connection == "PhoneBridge paired Wi-Fi Direct"
    profile = active_networks()[interface]
    assert str(uuid.UUID(profile)) == profile
    with (path / "fixture.bin").open("rb", buffering=0) as previous:
        assert previous.read(32) == original[:32]
        # Drop only the app's temporary group. The Files view must reacquire it by itself.
        sp.run(["nmcli", "--wait", "12", "connection", "down", "uuid", profile],
               check=True, capture_output=True, timeout=16)
        wait_until(lambda: not ctl("files.mount.status")["online"], 18, "The mount did not notice the lost link")
        def recovered():
            folder = ctl("files.mount.status")
            assert folder["mounted"] and folder["path"] == str(path), "The original mount was removed"
            return folder["online"]
        wait_until(recovered, 100, "The mount did not reconnect to the same paired Galaxy")
        try:
            previous.read(16)
        except OSError as e:
            assert e.errno == errno.ESTALE, e
        else:
            raise AssertionError("A handle from the interrupted connection was accepted")
    assert (path / "fixture.bin").read_bytes() == original


def verify(use_pc_wifi=False, check_reconnect=False):
    serial = usb_serial()
    folder = ctl("files.mount.status")
    if folder["mounted"] or folder["available"] or ctl("status")["activeCalls"]:
        raise RuntimeError("The paired phone must be idle with no existing shared folder")
    networks = active_networks() if use_pc_wifi else {}
    with tempfile.TemporaryFile("w+") as log:
        test = sp.Popen(["adb", "-s", serial, "shell", "am", "instrument", "-w", "-r", "-e", "physicalMount", "true",
                         "-e", "class", "dev.localworkbench.phonebridge.share.DesktopFolderDeviceTest#pairedDesktopMount",
                         "dev.localworkbench.phonebridge.test/androidx.test.runner.AndroidJUnitRunner"], stdout=log, stderr=log)
        mounted = False
        try:
            def progress():
                return os.pread(log.fileno(), 128 * 1024, 0).decode(errors="replace")
            def ready():
                if test.poll() is not None:
                    raise RuntimeError(progress()[-1800:])
                return "fixture=" in progress()
            wait_until(ready, 30, "The phone did not create its test folder")
            if use_pc_wifi and not ctl("status")["connected"]:
                connect = ctl("files.mount.connect")
                assert connect["ok"], connect
            def export():
                if test.poll() is not None:
                    raise RuntimeError(progress()[-1800:])
                state = ctl("files.mount.status")
                if state["available"]:
                    label = state["name"]
                    assert str(uuid.UUID(label)) == label, "The phone did not export a generated fixture"
                    assert "fixture=" + label in progress(), "The export belongs to a different session"
                    return state
                return None
            wait_until(export, 190, "No synthetic folder arrived over the paired Wi-Fi Direct connection")
            state = ctl("status")
            assert state["connected"] and state["transport"] == "wifi-p2p" and state["interface"]
            route = json.loads(sp.check_output(["ip", "-j", "-4", "route", "get", state["peerAddress"]]))[0]
            assert route["dev"] == state["interface"] and route["prefsrc"] == state["listenAddress"] and "gateway" not in route
            verifier = Path(__file__).resolve().parents[1] / "backend/tests/direct_status.py"
            radio = json.loads(sp.check_output([sys.executable, "-B", str(verifier)], text=True, timeout=60))
            assert radio["freshDeviceStatusAcknowledged"] and radio["galaxyRouteIsOnLink"]
            if use_pc_wifi:
                connected = active_networks()
                assert all(connected.get(device) == profile for device, profile in networks.items()
                           if device != state["interface"])
            start = ctl("files.mount.start")
            assert start["ok"], start
            mounted = True
            path = Path(start["path"])
            assert os.path.ismount(path)
            assert {p.name for p in path.iterdir()} == {"fixture.bin"}
            original = bytes((i*19+11) % 256 for i in range(32768)) * 8
            if check_reconnect:
                verify_reconnect(path, state["interface"], original)
            with (path / "fixture.bin").open("rb", buffering=0) as f:
                f.seek(100001); assert f.read(89) == original[100001:100090]
                f.seek(100005); assert f.read(16) == original[100005:100021]
            (path / "verified").mkdir()
            shutil.copyfile(path / "fixture.bin", path / "working")
            with (path / "working").open("r+b", buffering=0) as f:
                f.seek(100001); f.write(b"PhoneBridge"); os.fsync(f.fileno())
            (path / "verified/edited.bin").write_bytes(b"old")
            os.replace(path / "working", path / "verified/edited.bin")
            expected = bytearray(original); expected[100001:100012] = b"PhoneBridge"
            assert (path / "verified/edited.bin").read_bytes() == expected
            assert (path / "fixture.bin").read_bytes() == original
            (path / "complete").touch()
            test.wait(25)
            result = progress()
            assert "OK (1 test)" in result, result[-1800:]
            wait_until(lambda: not ctl("files.mount.status")["mounted"], 10, "Phone permission revocation did not unmount")
            if use_pc_wifi:
                wait_until(lambda: not ctl("files.mount.status").get("usingRadio") and active_networks() == networks,
                           45, "Unmount did not restore the original network connections")
            print(json.dumps(dict(interface=state["interface"], gateway=False, wifiStandard=state["wifiStandard"],
                frequencyMHz=state["wifiFrequencyMHz"], phoneOwnsGroup=radio["galaxyIsP2pOwner"], bytes=len(expected),
                sourceSha256=hashlib.sha256(original).hexdigest(), editedSha256=hashlib.sha256(expected).hexdigest(),
                androidVerifiedEdit=True, androidRevocationUnmounted=True, checkedNetworkRestoration=use_pc_wifi,
                checkedRadioReconnection=check_reconnect)))
        finally:
            if (mounted and ctl("files.mount.status")["mounted"]) or (use_pc_wifi and ctl("files.mount.status").get("usingRadio")):
                ctl("files.mount.stop")
            # The instrumented phone owns the grant. Let its finally block remove the fixture.
            if test.poll() is None:
                test.wait(timeout=265)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--use-pc-wifi", action="store_true", help="Use the Files view’s temporary direct connection action")
    parser.add_argument("--check-reconnect", action="store_true", help="Interrupt the temporary Wi-Fi Direct group and verify automatic reconnection")
    args = parser.parse_args()
    if args.check_reconnect and not args.use_pc_wifi:
        parser.error("--check-reconnect requires --use-pc-wifi")
    verify(args.use_pc_wifi, args.check_reconnect)
