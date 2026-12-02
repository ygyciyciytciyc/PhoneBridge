#!/usr/bin/env python3
from pathlib import Path
import shutil
import subprocess

sound = Path(__file__).with_name("done.wav")

players = [
    ("pw-play", [str(sound)]),
    ("paplay", [str(sound)]),
    ("aplay", ["-q", str(sound)]),
    ("ffplay", ["-nodisp", "-autoexit", "-loglevel", "quiet", str(sound)]),
]

for exe, args in players:
    path = shutil.which(exe)
    if not path:
        continue

    try:
        subprocess.Popen(
            [path, *args],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        raise SystemExit(0)
    except Exception:
        pass

print("\a", end="", flush=True)
