#!/usr/bin/env python3
from pathlib import Path
import shutil
import sys

HOME = Path.home()
APP = HOME / ".config/quickshell/StatusbarApp"
BACKUP_ROOT = APP / "notes-backups"
STATUSBAR = APP / "StatusbarWindow.qml"
OVERRIDE = HOME / ".config/ml4w-statusbar/statusbar.json"

if not BACKUP_ROOT.exists():
    print("No notes backups found.", file=sys.stderr)
    raise SystemExit(1)

backups = sorted([p for p in BACKUP_ROOT.iterdir() if p.is_dir()])
if not backups:
    print("No notes backups found.", file=sys.stderr)
    raise SystemExit(1)

latest = backups[-1]
src_status = latest / "StatusbarWindow.qml"
src_config = latest / "statusbar.json"

if not src_status.exists() or not src_config.exists():
    print(f"Incomplete backup: {latest}", file=sys.stderr)
    raise SystemExit(1)

shutil.copy2(src_status, STATUSBAR)
shutil.copy2(src_config, OVERRIDE)
print(f"Restored: {latest}")
print("The notes text file was intentionally NOT deleted.")
