"""USB-observed backup and restore using only a temporary DocumentsProvider tree and contact card."""
import argparse
from contextlib import suppress
import json
import os
from pathlib import Path
import re
import secrets
import subprocess as sp
import sys
import tempfile
import time

from galaxy_usb import usb_serial
from verify_desktop_mount import active_networks, wait_until

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "desktop"))
from backup_store import Phone, Repository, ipc


def verify(use_pc_wifi=False):
    networks = active_networks() if use_pc_wifi else {}
    if ipc("files.mount.status")["available"] or ipc("files.mount.status")["mounted"] or ipc("status")["activeCalls"]:
        raise RuntimeError("An existing folder or call is in use")
    serial = usb_serial()
    with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryFile("w+b") as log:
        work = Path(tmp)
        repo = Repository(work / "repository", secrets.token_urlsafe(48))
        case = "dev.localworkbench.phonebridge.share.DesktopFolderDeviceTest#pairedDesktopBackup"
        app = "dev.localworkbench.phonebridge"
        proc = sp.Popen(["adb", "-s", serial, "shell", "am", "instrument", "-w", "-r", "-e", "class", case,
                         "-e", "physicalBackup", "yes", app + ".test/androidx.test.runner.AndroidJUnitRunner"], stdout=log, stderr=log)
        completed = False
        marker = None
        root = None
        radio = False
        try:
            end = time.monotonic() + 110
            while time.monotonic() < end:
                report = os.pread(log.fileno(), 10000, 0).decode()
                state = ipc("files.mount.status")
                fixture = re.search(r"^INSTRUMENTATION_STATUS: backupFixture=([0-9a-f-]{36})[ \t\r]*$", report, re.M)
                if fixture:
                    marker = ["adb", "-s", serial, "shell", "run-as", app, "touch", "cache/backup-verified-" + fixture[1]]
                    if state["available"] and state.get("source"):
                        break
                    if use_pc_wifi and not radio and not ipc("status")["connected"]:
                        ipc("files.mount.connect")
                        radio = True
                if proc.poll() is not None:
                    raise RuntimeError(report)
                time.sleep(.5)
            else:
                raise RuntimeError("The generated folder did not connect to the desktop")
            phone = Phone(state["deviceId"])
            root = Path(phone.folder(start=True)["path"])
            assert "contact-card" in phone.record("list")["kinds"]
            one = repo.backup(phone, ["Documents"], ["contact-card"])
            print("First complete snapshot", one["snapshot_id"][:12], flush=True)
            a = root / "Documents/generated.txt"
            sibling = root / "Documents/untouched.txt"
            a.write_text("Second version")
            sibling.write_text("Keep this edit")
            generated = work / "generated.json"
            generated.write_text(json.dumps({"format":1, "kind":"contact-card", "data":{"name":"Generated backup edited"}}))
            phone.restore_record("contact-card", generated)
            two = repo.backup(phone, ["Documents"], ["contact-card"])
            assert len(repo.snapshots(phone.device)) == 2 and two["snapshot_id"] != one["snapshot_id"]
            selected = [phone.files + "/Documents/generated.txt", phone.records + "/contact-card.json"]
            assert repo.restore(phone, one["snapshot_id"], selected) == 2
            assert a.read_text() == "Generated before backup" and sibling.read_text() == "Keep this edit"
            repo.retain(phone, (1,0,0,0))
            assert [s["id"] for s in repo.snapshots(phone.device)] == [two["snapshot_id"]]
            repo.run("check", "--read-data")
            # Coordinate the fixture over USB. Closing its grant from inside a FUSE create
            # could tear down the last RPC before the desktop received its acknowledgment.
            sp.run(marker, check=True, timeout=10)
            completed = True
            proc.wait(timeout=25)
            result = os.pread(log.fileno(), 20000, 0).decode()
            if "OK (1 test)" not in result:
                raise RuntimeError("The S26 rejected the restored fixture. " + result[-1600:])
            print("S26 independently verified restored file, preserved sibling and original generated contact card. Retention and repository check passed.")
        finally:
            if not completed and marker and proc.poll() is None:
                with suppress(OSError, sp.TimeoutExpired):
                    sp.run(marker, timeout=10, check=False)
            if root or radio:
                ipc("files.mount.stop")
            if radio:
                wait_until(lambda: all(active_networks().get(k)==v for k,v in networks.items()),45,
                           "Original desktop network was not restored")
            if not completed and proc.poll() is None:
                # Let the handset run its cleanup even after a desktop failure.
                proc.wait(timeout=435)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--use-pc-wifi", action="store_true", help="Use Share’s temporary phone-host route when disconnected")
    verify(parser.parse_args().use_pc_wifi)
