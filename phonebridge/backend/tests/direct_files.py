"""Round-trip a generated file without losing the real desktop call group on the paired Galaxy."""
import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
from galaxy_usb import usb_serial

PACKAGE = "dev.localworkbench.phonebridge"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"

def command(*args, timeout=12):
    return subprocess.check_output(args, text=True, timeout=timeout)

def local(op, payload=None):
    return json.loads(command("companionctl", op, json.dumps(payload or {})))

def verify(during_call=False):
    serial = usb_serial()
    adb = ["adb", "-s", serial, "shell"]
    name = "PB-P2P-" + uuid.uuid4().hex + ".bin"
    blob = os.urandom(180245)
    digest = hashlib.sha256(blob).hexdigest()
    downloads = Path(command("xdg-user-dir", "DOWNLOAD").strip())
    if not downloads.is_absolute() or downloads == Path.home():
        downloads = Path.home() / "Downloads"
    received = downloads / "PhoneBridge" / name
    assert not received.exists()
    with tempfile.TemporaryDirectory(prefix="phonebridge-test-") as work:
        source = Path(work) / name
        source.write_bytes(blob)
        test = subprocess.Popen([*adb, "am", "instrument", "-w", "-e", "class", PACKAGE + ".DesktopFilesTest",
                                 "-e", "p2pFile", name, "-e", "p2pSha", digest,
                                 "-e", "duringSimCall", str(during_call).lower(), RUNNER],
                                stdout=subprocess.PIPE, text=True)
        try:
            until = time.monotonic() + 110
            while time.monotonic() < until:
                log = command(*adb, "logcat", "-d", "-s", "PhoneBridgeFileTest:I")
                if "Ready " + name in log and local("status")["connected"]:
                    break
                if test.poll() is not None:
                    raise RuntimeError(test.communicate()[0][:2300])
                time.sleep(.5)
            else:
                raise TimeoutError("The test did not authenticate with the paired PC")
            call_id = None
            if during_call:
                print("Ready for an incoming SIM call. Answer on the desktop.", flush=True)
                until = time.monotonic() + 235
                while time.monotonic() < until:
                    rows = local("backend.get_state").get("calls", [])
                    call_id = next((r["id"] for r in rows if r.get("provider") == "cellular" and r["state"] == "ACTIVE"), None)
                    if call_id:
                        break
                    if test.poll() is not None:
                        raise RuntimeError(test.communicate()[0][:2300])
                    time.sleep(.3)
                else:
                    raise TimeoutError("No active SIM call was observed")
            before = local("status")
            assert local("files.send", {"paths": [str(source)]})["ok"]
            previous = None
            until = time.monotonic() + (380 if during_call else 165)
            received_during_call = False
            while time.monotonic() < until and test.poll() is None:
                status = local("files.status")
                stage = (status["phase"], status["bytes"])
                if stage != previous:
                    print(*stage, flush=True)
                    if stage == ("Sent", len(blob)):
                        assert local("device.dialer.probe")["ok"]
                        command(*adb, "run-as", PACKAGE, "touch", "cache/" + name + ".confirmed")
                    previous = stage
                if during_call and not received_during_call and stage == ("Received", len(blob)):
                    rows = local("backend.get_state").get("calls", [])
                    assert any(r["id"] == call_id and r["state"] == "ACTIVE" for r in rows)
                    log = command(*adb, "logcat", "-d", "-s", "PhoneBridgeFileTest:I")
                    if "In-call transfer verified " + name in log:
                        assert hashlib.sha256(received.read_bytes()).hexdigest() == digest
                        received_during_call = True
                        print("Verified both transfers during the same active SIM call. You can hang up.", flush=True)
                time.sleep(.5)
            output = test.communicate(timeout=10)[0]
            print(output[:2300], flush=True)
            assert "OK (1 test)" in output
            assert not during_call or received_during_call
            assert hashlib.sha256(received.read_bytes()).hexdigest() == digest
            route=local("files.status")["route"]
            assert route["interface"] == before["interface"] and route["senderHost"] == before["peerAddress"]
            print(f"Verified {len(blob)} bytes in each direction on the same desktop-owned group.")
        finally:
            if test.poll() is None:
                test.terminate()
                test.wait(timeout=5)
            if received.exists() and hashlib.sha256(received.read_bytes()).hexdigest() == digest:
                received.unlink()

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--during-call", action="store_true", help="Wait for a live SIM call and verify it spans both transfers.")
    verify(parser.parse_args().during_call)
