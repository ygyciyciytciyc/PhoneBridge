"""Exercise the actual rollback routine against a temporary copy of a deployed release."""

import hashlib
import importlib.util
import json
import shutil
import stat
import sys
import tempfile
from pathlib import Path
from unittest.mock import patch


def check_rollback(archive):
    path = Path(__file__).resolve().parents[1] / "install.py"
    spec = importlib.util.spec_from_file_location("phonebridge_installer", path)
    installer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(installer)
    entries = installer.check_restore(archive)

    with tempfile.TemporaryDirectory(prefix="phonebridge-rollback-") as directory:
        root = Path(directory)
        backup = root / "backup"
        backups = shutil.copytree(archive, backup)
        installed = root / "installed"
        installed.mkdir()
        unit = None
        for row in entries:
            live = Path(row["dest"])
            dest = installed / live.name
            shutil.copyfile(live, dest)
            row["dest"] = str(dest)
            if live.name == "phonebridge.service":
                unit = dest
        assert unit is not None
        (backups / "manifest.json").write_text(json.dumps(entries))

        with (
            patch.object(installer, "UNIT", unit),
            patch.object(installer, "no_active_calls"),
            patch.object(installer, "run") as systemctl,
        ):
            installer.rollback(backup)
        assert [c.args for c in systemctl.call_args_list] == [
            ("systemctl", "--user", "stop", "phonebridge.service"),
            ("systemctl", "--user", "daemon-reload"),
            ("systemctl", "--user", "start", "phonebridge.service"),
        ]
        for row in entries:
            dest = Path(row["dest"])
            if row.get("originalLink"):
                assert dest.readlink() == Path(row["originalLink"])
            elif row["before"]:
                assert (
                    hashlib.sha256(dest.read_bytes()).digest()
                    == hashlib.sha256((backup / row["before"]).read_bytes()).digest()
                )
                assert stat.S_IMODE(dest.stat().st_mode) == row["mode"]
            else:
                assert not dest.exists() and not dest.is_symlink()
        print(
            f"PASS original files, modes and added-file removal for {len(entries)} managed paths"
        )


if __name__ == "__main__":
    check_rollback(Path(sys.argv[1]).resolve())
