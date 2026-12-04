#!/usr/bin/env python3
"""Collect installable PhoneBridge assets for a GitHub Release."""

import argparse
import hashlib
import shutil
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FILES = (
    "PhoneBridge-Companion.apk",
    "PhoneBridge-Desktop-linux-x86_64.tar.gz",
    "PhoneBridge-Phone.apk",
    "PhoneBridge-Share.apk",
)


def checksums(folder, files=FILES):
    lines = []
    for name in files:
        path = folder / name
        if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"Expected a nonempty regular file at {path}")
        digest = hashlib.sha256()
        with path.open("rb") as handle:
            for block in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(block)
        lines.append(f"{digest.hexdigest()}  {name}\n")
    return "".join(lines)


def prepare(builds, output):
    webcam = "PhoneBridge-Webcam.apk"
    files = (*FILES, webcam) if (builds / webcam).exists() or (builds / webcam).is_symlink() else FILES
    expected = checksums(builds, files)
    manifest = builds / "SHA256SUMS"
    if manifest.is_file():
        recorded = {}
        for line in manifest.read_text(encoding="utf-8").splitlines():
            fields = line.split(maxsplit=1)
            if len(fields) == 2:
                name = fields[1].removeprefix("*").removeprefix("./")
                if name in files:
                    if name in recorded:
                        raise ValueError(f"Duplicate checksum for {name} in {manifest}")
                    recorded[name] = fields[0].lower()
        for line in expected.splitlines():
            digest, name = line.split("  ", 1)
            if recorded.get(name) != digest:
                raise ValueError(f"Missing or mismatched checksum for {name} in {manifest}")

    if output.exists() or output.is_symlink():
        assets = output / "assets"
        sums = output / "SHA256SUMS"
        if (output.is_dir() and not output.is_symlink()
                and assets.is_dir() and not assets.is_symlink()
                and {p.name for p in assets.iterdir()} == set(files)
                and sums.is_file() and not sums.is_symlink()
                and sums.read_text(encoding="utf-8") == expected == checksums(assets, files)):
            return
        raise ValueError(f"{output} already exists and differs. Choose a new output directory.")

    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temp:
        ready = Path(temp) / "release"
        assets = ready / "assets"
        assets.mkdir(parents=True)
        for name in files:
            shutil.copyfile(builds / name, assets / name)
        if checksums(assets, files) != expected:
            raise ValueError("A build changed while it was being copied. Run the command again.")
        (ready / "SHA256SUMS").write_text(expected, encoding="utf-8")
        ready.rename(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("builds", nargs="?", type=Path, default=ROOT / "releases",
                        help="Folder containing the signed APKs and Linux archive")
    parser.add_argument("output", nargs="?", type=Path, default=ROOT / "dist/github-release",
                        help="Output directory (an identical previous run is accepted)")
    args = parser.parse_args()
    try:
        prepare(args.builds, args.output)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    print(f"Release files are in {args.output / 'assets'}")
    print(f"SHA-256 checksums for the release notes are in {args.output / 'SHA256SUMS'}")
