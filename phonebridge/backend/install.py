"""Deploy a tested desktop release with an atomic binary switch and reversible UI changes."""

import argparse
import datetime
import hashlib
import json
import os
import shutil
import socket
import sqlite3
import subprocess
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
PROJECT = ROOT.parent
CONFIG = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config"))
DATA = (
    Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local/state")) / "phonebridge"
)
RUNTIME = (
    Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")) / "phonebridge"
)
WIDGET = CONFIG / "quickshell/CallApp"
WP_SCRIPT = Path(os.environ.get("XDG_DATA_HOME") or Path.home()/".local/share")/"wireplumber/scripts/phonebridge-call-owner.lua"
WP_CONFIG = CONFIG/"wireplumber/wireplumber.conf.d/91-phonebridge-call-owner.conf"
WP_FILES = (WP_SCRIPT, WP_CONFIG)
UNIT = CONFIG / "systemd/user/phonebridge.service"
ALIAS = UNIT.with_name("companion.service")
BIN = Path.home() / ".local/bin/companionctl"
ARCHIVE = PROJECT / "verification/native-backups"
NAMES = (
    "PhoneCompanion.qml",
    "PhoneContacts.qml",
    "BridgeMessages.qml",
    "PhoneDialPad.qml",
    "RingtoneAudio.qml",
    "BridgeCallCard.qml",
    "CallHub.qml",
    "CallCard.qml",
    "CallStrip.qml",
    "LiveCall.qml",
    "LivePhoneBridge.qml",
    "PhoneBook.qml",
    "RingtoneSettings.qml",
    "phonebridge_client.py",
    "ringtone_audio.py",
)
TRANSFER_QML = PROJECT.parent / "quickshell/CallApp/TransferNotice.qml"
TRANSFER_PATCH = ("patch", "--force", "--silent", "--fuzz=0", "-p1", "-i", str(ROOT / "transfer-notice.patch"))
ENGINE_SETTINGS_PATCH = ("patch", "--force", "--silent", "--fuzz=0", "-p1", "-i", str(ROOT / "file-engine-settings.patch"))
FEATURE_PATCHES = [("patch", "--force", "--silent", "--fuzz=0", "-p1", "-i", str(ROOT / name))
                for name in ("spam-settings.patch", "spam-events.patch", "contact-messaging.patch", "remote-screen.patch", "clipboard-history.patch", "control-center.patch", "device-backups.patch")]


def run(*a, **kw):
    return subprocess.run(a, check=True, **kw)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def managed_file(path, content, mode):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as t:
        t.write(content)
        os.fchmod(t.fileno(), mode)
        t.flush()
        os.fsync(t.fileno())
    os.replace(t.name, path)


def request(op):
    with socket.socket(socket.AF_UNIX) as s:
        s.settimeout(3)
        s.connect(str(RUNTIME / "control.sock"))
        s.sendall((json.dumps({"op": op}) + "\n").encode())
        return json.loads(s.makefile("rb").readline(8 * 1024 * 1024))


def no_active_calls():
    try:
        # Legacy status does not contain a call count. Subscribe for the initial snapshot.
        r = request("subscribe").get("data", {})
    except (OSError, ValueError):
        return
    if r.get("calls") or r.get("voicemail", {}).get("callId") or any(d.get("callCount") for d in r.get("devices", [])):
        raise SystemExit("Deployment deferred while a call is active.")
    if r.get("sharing", {}).get("phase") in ("Sending","Receiving"):
        raise SystemExit("Deployment deferred while a file transfer is active.")


def check_restore(folder):
    entries = json.loads((folder / "manifest.json").read_text())
    for item in entries:
        dest = Path(item["dest"])
        if not dest.is_file() or sha(dest.read_bytes()) != item["after"]:
            raise SystemExit(f"Edited after installation, preserved: {dest}")
        if item["before"] and not (folder / item["before"]).is_file():
            raise SystemExit(f"Missing rollback file for {dest}")
    return entries


def original_rollback(folder, entries):
    original = ARCHIVE.parent / "native-restore"
    original.mkdir(exist_ok=True, mode=0o700)
    history = sorted(ARCHIVE.glob("*/manifest.json"))
    merged = []
    for latest in entries:
        dest = latest["dest"]
        earliest = None
        for manifest in history:
            for e in json.loads(manifest.read_text()):
                if e["dest"] == dest:
                    earliest = (manifest.parent, e)
                    break
            if earliest:
                break
        past, first = earliest
        row = dict(first, after=latest["after"])
        if row["before"] and not (original / row["before"]).exists():
            shutil.copy2(past / row["before"], original / row["before"])
        merged.append(row)
    # A UI-only update covers a subset of the original installation.
    manifest = original / "manifest.json"
    if manifest.exists():
        updated = {row["dest"] for row in merged}
        merged.extend(row for row in json.loads(manifest.read_text()) if row["dest"] not in updated)
    managed_file(
        original / "manifest.json", json.dumps(merged, indent=2).encode(), 0o600
    )
    return original


def rollback(folder, strict=True):
    entries = (
        check_restore(folder)
        if strict
        else json.loads((folder / "manifest.json").read_text())
    )
    no_active_calls()
    reload_audio = any(Path(e["dest"]) in WP_FILES and (not e["before"] or
        not Path(e["dest"]).exists() or Path(e["dest"]).read_bytes() != (folder/e["before"]).read_bytes()) for e in entries)
    backend = any(Path(e["dest"]) == UNIT for e in entries)
    if backend:
        run("systemctl", "--user", "stop", "phonebridge.service")
    for i in entries:
        dest = Path(i["dest"])
        if i.get("originalLink"):
            dest.unlink(missing_ok=True)
            dest.symlink_to(i["originalLink"])
        elif i["before"]:
            managed_file(dest, (folder / i["before"]).read_bytes(), i["mode"])
        else:
            dest.unlink(missing_ok=True)
    if backend:
        run("systemctl", "--user", "daemon-reload")
    if reload_audio:
        run("systemctl","--user","try-restart","wireplumber.service")
    if backend and UNIT.is_file():
        run("systemctl", "--user", "start", "phonebridge.service")


def backup_file(folder, dest, after):
    before = dest.name if dest.exists() else None
    if before:
        shutil.copy2(dest, folder / before)
    return {"dest": str(dest), "before": before,
            "mode": dest.stat().st_mode & 0o777 if before else 0o600,
            "after": sha(after), "originalLink": os.readlink(dest) if dest.is_symlink() else None}


def install_transfer_notice():
    """Add the transfer card to an already-integrated custom bar between calls."""
    no_active_calls()
    with tempfile.TemporaryDirectory() as work:
        temp = Path(work)
        names = ("CallCard.qml", "CallHub.qml")
        for name in names:
            shutil.copy2(WIDGET / name, temp / name)
        if subprocess.run([*TRANSFER_PATCH, "--dry-run", "--reverse"], cwd=temp, capture_output=True).returncode:
            run(*TRANSFER_PATCH, "--dry-run", cwd=temp)
            run(*TRANSFER_PATCH, cwd=temp)
        notice = WIDGET / TRANSFER_QML.name
        changes = {notice: TRANSFER_QML.read_bytes()}
        changes.update({WIDGET / name: (temp / name).read_bytes() for name in names})
        changes = {path: data for path, data in changes.items() if not path.exists() or path.read_bytes() != data}
        if not changes:
            print("Transfer notification already installed.")
            return
        if notice in changes and notice.exists():
            saved = ARCHIVE.parent / "native-restore/manifest.json"
            managed = json.loads(saved.read_text()) if saved.is_file() else []
            if not any(row["dest"] == str(notice) and row["after"] == sha(notice.read_bytes()) for row in managed):
                raise SystemExit(f"Preserved locally edited widget: {notice}")
        folder = ARCHIVE / datetime.datetime.now().strftime("%Y%m%d-%H%M%S-%f")
        folder.mkdir(mode=0o700, parents=True)
        entries = [backup_file(folder, path, data) for path, data in changes.items()]
        (folder / "manifest.json").write_text(json.dumps(entries, indent=2))
        try:
            for entry in entries:
                path = Path(entry["dest"])
                managed_file(path, changes[path], entry["mode"])
            check_restore(folder)
            original_rollback(folder, entries)
        except BaseException:
            rollback(folder, False)
            raise
        print("Installed the transfer notification. Widget backup:", folder)


def install():
    os.umask(0o077)
    binary = ROOT / "build/cachyos-companiond"
    cli = ROOT / "build/companionctl"
    mount_helper = ROOT / "build/phonebridge-fs"
    clipboard_binary = ROOT / "build/phonebridge-clipboard"
    if not all(p.is_file() for p in (binary, cli, mount_helper, clipboard_binary)):
        raise SystemExit("Build the daemon, CLI, clipboard and FUSE helpers before installing.")
    p2p_helper = (ROOT / "wifi/wifi_p2p.py").read_bytes()
    file_receiver = (ROOT / "wifi/receive_share.py").read_bytes()
    enhanced_files = (ROOT / "wifi/enhanced_files.py").read_bytes()
    file_accessory = (ROOT / "wifi/file_accessory.py").read_bytes()
    file_web = (ROOT / "wifi/file_web.py").read_bytes()
    file_rtc = (ROOT / "wifi/file_rtc.py").read_bytes()
    automation_audio = (ROOT / "automation_audio.py").read_bytes()
    voice_routes = (ROOT / "voice_routes.py").read_bytes()
    share_radio = (ROOT / "share_bluetooth.py").read_bytes()
    release_hash = sha(automation_audio + "".join(sha(blob) for blob in (binary.read_bytes(), cli.read_bytes(), mount_helper.read_bytes(), p2p_helper, file_receiver, enhanced_files, file_accessory, file_web, file_rtc, voice_routes, share_radio, clipboard_binary.read_bytes())).encode())[:20]
    release = Path.home() / ".local/lib/phonebridge/releases" / release_hash
    # Keep history across binary upgrades. Refuse to overwrite an unrelated command or unit alias.
    if BIN.exists() and not BIN.is_symlink():
        raise SystemExit("An unrelated companionctl already exists.")
    if BIN.is_symlink() and "phonebridge/releases/" not in str(BIN.resolve()):
        raise SystemExit("Unrelated companionctl symlink.")
    if ALIAS.exists() and (not ALIAS.is_symlink() or ALIAS.resolve() != UNIT.resolve()):
        raise SystemExit("An unrelated companion.service already exists.")
    no_active_calls()
    folder = ARCHIVE / (datetime.datetime.now().strftime("%Y%m%d-%H%M%S-%f"))
    folder.mkdir(mode=0o700, parents=True)
    with tempfile.TemporaryDirectory() as tmp:
        temp = Path(tmp)
        for n in NAMES:
            shutil.copy2(WIDGET / n, temp / n)
        for feature_patch in reversed(FEATURE_PATCHES):
            if subprocess.run([*feature_patch, "--dry-run", "--reverse"], cwd=temp, capture_output=True).returncode == 0:
                run(*feature_patch, "--reverse", cwd=temp)
        if subprocess.run([*ENGINE_SETTINGS_PATCH, "--dry-run", "--reverse"], cwd=temp, capture_output=True).returncode == 0:
            run(*ENGINE_SETTINGS_PATCH, "--reverse", cwd=temp)
        if subprocess.run([*TRANSFER_PATCH, "--dry-run", "--reverse"], cwd=temp, capture_output=True).returncode == 0:
            run(*TRANSFER_PATCH, "--reverse", cwd=temp)
        alert_patch=("patch","--force","--silent","--fuzz=0","-p1","-i",str(ROOT/"ringtone-alert.patch"))
        if subprocess.run([*alert_patch,"--dry-run","--reverse"],cwd=temp,capture_output=True).returncode==0:
            run(*alert_patch,"--reverse",cwd=temp)
        # Work with the user's current sources. Refuse a partial or conflicting UI patch.
        patch = (
            "patch",
            "--batch",
            "--silent",
            "-p1",
            "-i",
            str(ROOT / "widget.patch"),
        )
        forward = subprocess.run(
            [*patch, "--dry-run", "--forward"],
            cwd=temp,
            capture_output=True,
            check=False,
        )
        if forward.returncode == 0:
            run(*patch, "--forward", cwd=temp)
        elif subprocess.run(
            [*patch, "--dry-run", "--reverse"],
            cwd=temp,
            capture_output=True,
            check=False,
        ).returncode:
            # Upgrade only files that still exactly match a release we installed.
            archives = sorted(ARCHIVE.glob("*/manifest.json"))
            for name in NAMES:
                dest = WIDGET / name
                snapshots = [
                    (m.parent, e)
                    for m in archives
                    for e in json.loads(m.read_text())
                    if e["dest"] == str(dest)
                ]
                if not snapshots:
                    continue
                if sha(dest.read_bytes()) != snapshots[-1][1]["after"]:
                    raise SystemExit(f"Preserved locally edited widget: {name}")
                first, entry = snapshots[0]
                shutil.copyfile(first / entry["before"], temp / name)
            run(*patch, "--forward", cwd=temp)
        # Apply the ringtone fix independently so an already-patched widget or
        # unrelated local edits do not need to be replaced.
        if subprocess.run([*alert_patch,"--dry-run","--forward"],cwd=temp,capture_output=True).returncode==0:
            run(*alert_patch,"--forward",cwd=temp)
        elif subprocess.run([*alert_patch,"--dry-run","--reverse"],cwd=temp,capture_output=True).returncode:
            raise SystemExit("Preserved locally edited ringtone player; the alert patch did not apply.")
        extras = {WIDGET / name:(ROOT / "widget" / name).read_bytes()
                  for name in ("pear_ringtone.py", "PhoneSharing.qml")}
        for name in ("remote_control.py", "remote_media.py", "device_backups.py", "backup_store.py"):
            extras[WIDGET / name] = (PROJECT.parent / "desktop" / name).read_bytes()
        run(*TRANSFER_PATCH, cwd=temp)
        run(*ENGINE_SETTINGS_PATCH, cwd=temp)
        for feature_patch in FEATURE_PATCHES:
            run(*feature_patch, cwd=temp)
        for name in ("SpamSettings.qml", "DeviceCenter.qml", "DialRoutePicker.qml"):
            extras[WIDGET / name] = (TRANSFER_QML.parent / name).read_bytes()
        extras[WIDGET / TRANSFER_QML.name] = TRANSFER_QML.read_bytes()
        extras.update({dest:(ROOT/"wireplumber"/dest.name).read_bytes() for dest in WP_FILES})
        if any(path.is_symlink() for path in WP_FILES):
            raise SystemExit("Preserved a symbolic link at the call audio policy path.")
        reload_audio = any(not path.exists() or path.read_bytes() != extras[path] for path in WP_FILES)
        for helper, helper_data in extras.items():
            if not helper.exists() or helper.read_bytes() == helper_data:
                continue
            managed = [
                e
                for m in sorted(ARCHIVE.glob("*/manifest.json"))
                for e in json.loads(m.read_text())
                if e["dest"] == str(helper)
            ]
            if not managed or sha(helper.read_bytes()) != managed[-1]["after"]:
                raise SystemExit(f"Preserved locally edited widget file: {helper.name}")
        unit = (
            "[Unit]\nDescription=CachyOS native Android desktop companion\nAfter=network.target pipewire.service wireplumber.service\nStartLimitIntervalSec=0\n\n"
            '[Service]\nType=simple\nExecStart="'
            + str(release / "cachyos-companiond")
            + '" --defer-calls\nRestart=always\nRestartSec=10\nTimeoutStopSec=5\nNoNewPrivileges=true\nUMask=0077\n\n[Install]\nWantedBy=default.target\n'
        ).encode()
        entries = []

        def record(dest, after):
            entries.append(backup_file(folder, dest, after))

        for n in NAMES:
            record(WIDGET / n, (temp / n).read_bytes())
        for helper, helper_data in extras.items():
            record(helper, helper_data)
        record(UNIT, unit)
        record(BIN, cli.read_bytes())
        record(ALIAS, unit)
        (folder / "manifest.json").write_text(json.dumps(entries, indent=2))
        # SQLite's backup API includes committed WAL data. Keep trust and catalog data private on this host.
        private_backup = DATA / "backups" / folder.name
        private_backup.mkdir(mode=0o700, parents=True)
        if (DATA / "bridge.sqlite").exists():
            with (
                sqlite3.connect(
                    "file:" + str(DATA / "bridge.sqlite") + "?mode=ro", uri=True
                ) as src,
                sqlite3.connect(private_backup / "bridge.sqlite") as dest,
            ):
                src.backup(dest)
                if dest.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='clipboard_entry'").fetchone():
                    dest.execute("PRAGMA secure_delete=ON")
                    dest.execute("DELETE FROM clipboard_entry")
                    dest.commit()
                    dest.execute("VACUUM")
        try:
            release.mkdir(parents=True, exist_ok=True)
            for path in (binary, cli, mount_helper, clipboard_binary):
                managed_file(release / path.name, path.read_bytes(), 0o700)
            run("systemctl", "--user", "stop", "phonebridge.service")
            managed_file(release / "wifi_p2p.py",p2p_helper,0o700)
            managed_file(release / "receive_share.py",file_receiver,0o700)
            managed_file(release / "enhanced_files.py",enhanced_files,0o700)
            managed_file(release / "file_accessory.py",file_accessory,0o700)
            managed_file(release / "file_web.py",file_web,0o600)
            managed_file(release / "file_rtc.py",file_rtc,0o600)
            managed_file(release / "automation_audio.py",automation_audio,0o700)
            managed_file(release / "voice_routes.py",voice_routes,0o700)
            managed_file(release / "share_bluetooth.py",share_radio,0o700)
            for helper, helper_data in extras.items():
                managed_file(helper, helper_data, 0o600)
            for n in NAMES:
                managed_file(
                    WIDGET / n,
                    (temp / n).read_bytes(),
                    (WIDGET / n).stat().st_mode & 0o777,
                )
            managed_file(UNIT, unit, 0o600)
            BIN.parent.mkdir(parents=True, exist_ok=True)
            for symlink, target in (
                (BIN, release / "companionctl"),
                (ALIAS, UNIT.name),
            ):
                staging = symlink.with_name(symlink.name + ".native-new")
                staging.symlink_to(target)
                os.replace(staging, symlink)
            run("systemctl", "--user", "daemon-reload")
            if reload_audio:
                run("systemctl","--user","try-restart","wireplumber.service")
            run("systemctl", "--user", "enable", "--now", "phonebridge.service")
            for _ in range(50):
                try:
                    if request("status").get("backend") == "cachyos-companiond":
                        break
                except (ValueError, OSError):
                    pass
                time.sleep(0.15)
            else:
                raise RuntimeError("New daemon did not become ready")
        except BaseException:
            rollback(folder, False)
            raise
        (PROJECT / "verification/native/rollback-path").write_text(str(folder) + "\n")
        original_rollback(folder, entries)
        print("Installed native companion. Rollback snapshot:", folder)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--restore", type=Path)
    parser.add_argument("--restore-original", action="store_true")
    parser.add_argument("--verify-restore", action="store_true")
    parser.add_argument("--transfer-notice-only", action="store_true",
                        help="Back up and update just the transfer popup in an existing native Quickshell widget")
    opt = parser.parse_args()
    if opt.transfer_notice_only:
        install_transfer_notice()
    elif opt.verify_restore:
        print(
            "Verified rollback manifest for",
            len(check_restore(ARCHIVE.parent / "native-restore")),
            "installed paths",
        )
    elif opt.restore_original:
        rollback(ARCHIVE.parent / "native-restore")
    elif opt.restore:
        rollback(opt.restore)
    else:
        install()
