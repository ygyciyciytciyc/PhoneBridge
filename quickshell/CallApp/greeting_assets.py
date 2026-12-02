"""Resolve greeting identifiers inside the managed library or shipped sound set."""
import os
from pathlib import Path
import re

LIBRARY = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share") / "quickshell/voicemail"
SOUNDS = Path(__file__).resolve().with_name("sounds")
PRESETS = {"generic", "friends", "business", "family", "busy"}


def asset_path(key):
    if isinstance(key, str) and re.fullmatch(r"[a-f0-9]{32}", key):
        return LIBRARY / (key + ".ogg")
    if isinstance(key, str) and key.startswith("preset:") and key[7:] in PRESETS:
        return SOUNDS / ("voicemail-" + key[7:] + ".ogg")
    return None
