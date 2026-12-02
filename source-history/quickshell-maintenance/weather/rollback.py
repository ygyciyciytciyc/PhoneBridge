#!/usr/bin/env python3
from __future__ import annotations

import shutil
import sys
from pathlib import Path

HOME = Path.home()
APP = HOME / ".config/quickshell/StatusbarApp"
WEATHER = APP / "weather"
LAST = WEATHER / ".last-backup"
STATUSBAR = APP / "StatusbarWindow.qml"


def main() -> int:
    if not LAST.exists():
        print("No weather backup marker found.", file=sys.stderr)
        return 1
    backup = Path(LAST.read_text(encoding="utf-8").strip())
    if not backup.exists():
        print(f"Backup directory is missing: {backup}", file=sys.stderr)
        return 1

    qml = backup / "StatusbarWindow.qml"
    if qml.exists():
        shutil.copy2(qml, STATUSBAR)

    path_file = backup / "settings-path.txt"
    if path_file.exists():
        target = Path(path_file.read_text(encoding="utf-8").strip())
        saved = backup / target.name
        if saved.exists():
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(saved, target)

    print(f"Restored: {backup}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
