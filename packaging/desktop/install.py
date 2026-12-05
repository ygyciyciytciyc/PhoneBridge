#!/usr/bin/env python3
"""Install one verified PhoneBridge desktop release for the current desktop user."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import tempfile
from uuid import uuid4

SOURCE = Path(__file__).resolve().parent


def read_manifest():
    manifest = (SOURCE / "FILES.sha256").read_bytes()
    entries = {}
    for line in manifest.decode().splitlines():
        digest, name = line.split("  ", 1)
        path = Path(name)
        if path.is_absolute() or ".." in path.parts or path in entries:
            raise SystemExit(f"Invalid manifest entry {name}")
        entries[path] = digest
    return hashlib.sha256(manifest).hexdigest()[:20], entries


def verify(root, entries):
    for name, digest in entries.items():
        path = root / name
        if not path.is_file() or path.is_symlink() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit(f"File verification failed for {path}")


def switch_link(path, target, backups):
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.is_symlink() and os.readlink(path) == str(target):
        return
    if path.is_dir() and not path.is_symlink():
        raise SystemExit(f"A directory already occupies {path}")
    if path.is_symlink() or path.exists():
        backups.mkdir(parents=True, exist_ok=True)
        backup = backups / path.name
        if path.is_symlink():
            previous = os.readlink(path)
            if not os.path.isabs(previous):
                previous = os.path.abspath(path.parent / previous)
            backup.symlink_to(previous)
        else:
            shutil.copy2(path, backup)
    temp_link = path.with_name("." + path.name + "-" + uuid4().hex)
    try:
        temp_link.symlink_to(target)
        os.replace(temp_link, path)
    finally:
        temp_link.unlink(missing_ok=True)


def audio_links(links, config, current, release, frontend):
    # The native daemon also opens its audio workers at this Quickshell path.
    widget = config / "quickshell/CallApp"
    bundled = current / "quickshell/CallApp"
    if not os.path.lexists(widget) and frontend != "standalone":
        links[widget] = bundled
    elif widget.is_dir() or not os.path.lexists(widget):
        assets = [Path(name) for name in ("ringtone_audio.py", "voicemail_media.py", "greeting_assets.py", "pear_ringtone.py")]
        assets.extend(path.relative_to(release / "quickshell/CallApp") for path in (release / "quickshell/CallApp/sounds").glob("*.ogg"))
        for asset in assets:
            if not os.path.lexists(widget / asset):
                links[widget / asset] = bundled / asset
    else:
        raise SystemExit(f"The audio widget path needs to be a directory: {widget}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--frontend", choices=("both", "standalone", "bar", "webcam"), default="both",
                        help="Register launchers for the selected desktop interface (default: both)")
    parser.add_argument("--user-home", type=Path, help="Stage a test installation in this directory")
    parser.add_argument("--ui-only", action="store_true",
                        help="Add an interface to an existing working daemon without switching its installation")
    args = parser.parse_args()
    home = (args.user_home or Path.home()).expanduser().resolve()
    config = home / ".config" if args.user_home else Path(os.environ.get("XDG_CONFIG_HOME") or home / ".config")
    data = home / ".local/share" if args.user_home else Path(os.environ.get("XDG_DATA_HOME") or home / ".local/share")
    base = home / ".local/lib/phonebridge"
    current = base / "current"
    version, entries = read_manifest()
    verify(SOURCE, entries)
    webcam_only = args.frontend == "webcam"
    if webcam_only:
        launchers = {Path("bin/phonebridge-webcam"), Path("dev.localworkbench.PhoneBridge.Webcam.desktop")}
        entries = {path: digest for path, digest in entries.items()
                   if path in launchers or path.is_relative_to("desktop/webcam")}
        if not launchers.issubset(entries) or Path("desktop/webcam/main.py") not in entries:
            raise SystemExit("This archive does not contain PhoneBridge Webcam.")
        manifest = "".join(f"{digest}  {path}\n" for path, digest in entries.items()).encode()
        version = hashlib.sha256(manifest).hexdigest()[:20]
    releases = base / "releases"
    releases.mkdir(parents=True, exist_ok=True)
    release = releases / (("webcam-" if webcam_only else "bundle-") + version)
    if not release.exists():
        with tempfile.TemporaryDirectory(dir=releases) as work:
            prepared = Path(work) / "bundle"
            for name in entries:
                target = prepared / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(SOURCE / name, target)
            if webcam_only:
                (prepared / "FILES.sha256").write_bytes(manifest)
            else:
                shutil.copy2(SOURCE / "FILES.sha256", prepared / "FILES.sha256")
            verify(prepared, entries)
            try:
                prepared.rename(release)
            except OSError:
                if not release.is_dir():
                    raise
    verify(release, entries)
    backup = base / "install-backups" / uuid4().hex[:12]
    ui_only = args.ui_only or webcam_only
    ui = release if ui_only else current
    links = {}
    if not ui_only:
        links = {
            home / ".local/bin/companionctl": current / "bin/companionctl",
            config / "systemd/user/phonebridge.service": current / "systemd/phonebridge.service",
            config / "wireplumber/wireplumber.conf.d/91-phonebridge-call-owner.conf": current / "wireplumber/91-phonebridge-call-owner.conf",
            data / "wireplumber/scripts/phonebridge-call-owner.lua": current / "wireplumber/phonebridge-call-owner.lua",
            current: Path("releases") / release.name,
        }
        audio_links(links, config, current, release, args.frontend)
    links[home / ".local/bin/phonebridge-webcam"] = ui / "bin/phonebridge-webcam"
    links[data / "applications/dev.localworkbench.PhoneBridge.Webcam.desktop"] = ui / "dev.localworkbench.PhoneBridge.Webcam.desktop"
    if args.frontend in ("both", "bar"):
        links[home / ".local/bin/phonebridge-bar"] = ui / "bin/phonebridge-bar"
        links[config / "systemd/user/phonebridge-bar.service"] = ui / "systemd/phonebridge-bar.service"
    if not webcam_only:
        links[home / ".local/bin/phonebridge-backups"] = ui / "bin/phonebridge-backups"
        links[home / ".local/bin/phonebridge-remote"] = ui / "bin/phonebridge-remote"
        links[data / "applications/dev.localworkbench.PhoneBridge.Remote.desktop"] = ui / "dev.localworkbench.PhoneBridge.Remote.desktop"
    if args.frontend in ("both", "standalone"):
        app_id = "dev.localworkbench.PhoneBridge"
        links[home / ".local/bin/phonebridge-desktop"] = ui / "bin/phonebridge-desktop"
        links[config / "systemd/user/phonebridge-desktop.service"] = ui / "systemd/phonebridge-desktop.service"
        links[data / "applications" / (app_id + ".desktop")] = ui / (app_id + ".desktop")
        links[data / "icons/hicolor/scalable/apps" / (app_id + ".svg")] = ui / "desktop/phonebridge.svg"
    for path in links:
        if path.is_dir() and not path.is_symlink():
            raise SystemExit(f"A directory already occupies {path}")
    for path, target in links.items():
        switch_link(path, target, backup)
    print(f"Installed {release}")
    if backup.exists():
        print(f"Previous launchers and unit definitions are in {backup}")
    if args.frontend == "webcam":
        print("Open PhoneBridge Webcam from your application menu or run phonebridge-webcam.")
    else:
        print("Start phonebridge.service and your selected interface using the steps in README.md.")


if __name__ == "__main__":
    main()
