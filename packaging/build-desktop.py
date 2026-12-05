#!/usr/bin/env python3
"""Build a self-contained desktop release from compiled binaries and the source snapshot."""
import argparse
import gzip
import hashlib
from pathlib import Path
import shutil
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BACKEND = ROOT / "phonebridge/backend"
DIST = ROOT / "packaging/desktop"


def archive(build, output):
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as work:
        payload = Path(work) / "PhoneBridge-Desktop"
        shutil.copytree(DIST, payload)
        shutil.copytree(ROOT / "quickshell", payload / "quickshell")
        shutil.copytree(ROOT / "desktop", payload / "desktop", ignore=shutil.ignore_patterns("__pycache__"))
        files = {
            "cachyos-companiond": build / "cachyos-companiond",
            "phonebridge-fs": build / "phonebridge-fs",
            "companionctl": build / "companionctl",
            "wifi_p2p.py": BACKEND / "wifi/wifi_p2p.py",
            "receive_share.py": BACKEND / "wifi/receive_share.py",
            "file_rtc.py": BACKEND / "wifi/file_rtc.py",
            "enhanced_files.py": BACKEND / "wifi/enhanced_files.py",
            "file_accessory.py": BACKEND / "wifi/file_accessory.py",
            "file_web.py": BACKEND / "wifi/file_web.py",
            "automation_audio.py": BACKEND / "automation_audio.py",
            "voice_routes.py": BACKEND / "voice_routes.py",
            "share_bluetooth.py": BACKEND / "share_bluetooth.py",
            "phonebridge-clipboard": build / "phonebridge-clipboard",
        }
        for name, source in files.items():
            dest = payload / "bin" / name
            shutil.copyfile(source, dest)
            dest.chmod(0o755)
        (payload / "bin/phonebridge-bar").chmod(0o755)
        (payload / "bin/phonebridge-desktop").chmod(0o755)
        support = payload / "support"
        support.mkdir()
        shutil.copy2(BACKEND / "wifi/firewall.fish", support)
        shutil.copytree(BACKEND / "wireplumber", payload / "wireplumber")
        for name in ("install-phone-client.sh", "phone_client.py", "phonebridge-client@.socket", "phonebridge-client@.service",
                     "install-owner.sh", "group_owner.py", "phonebridge-p2p@.socket", "phonebridge-p2p@.service"):
            shutil.copy2(BACKEND / "wifi" / name, support / name)
        entries = []
        for source in sorted(payload.rglob("*")):
            if source.is_symlink():
                raise SystemExit(f"Unexpected symlink in release {source}")
            if source.is_file():
                digest = hashlib.sha256(source.read_bytes()).hexdigest()
                entries.append(f"{digest}  {source.relative_to(payload).as_posix()}\n")
        (payload / "FILES.sha256").write_text("".join(entries))
        with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as handle:
            temp = Path(handle.name)
            try:
                with gzip.GzipFile(fileobj=handle, filename="", mode="wb", mtime=0) as zipped:
                    with tarfile.open(fileobj=zipped, mode="w") as tar:
                        for path in [payload, *sorted(payload.rglob("*"))]:
                            info = tar.gettarinfo(str(path), str(path.relative_to(payload.parent)))
                            info.uid = info.gid = info.mtime = 0
                            info.uname = info.gname = ""
                            if info.isfile():
                                with path.open("rb") as source:
                                    tar.addfile(info, source)
                            else:
                                tar.addfile(info)
                handle.flush()
                temp.chmod(0o644)
                temp.replace(output)
            finally:
                temp.unlink(missing_ok=True)
    print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bin_directory", type=Path, help="Directory holding cachyos-companiond and companionctl")
    parser.add_argument("tar_gz", type=Path, help="Destination .tar.gz file")
    args = parser.parse_args()
    archive(args.bin_directory.resolve(), args.tar_gz.resolve())
