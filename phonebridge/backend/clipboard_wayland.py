"""Filter one wl-paste --watch event. Clipboard text travels only over the worker pipe."""
import json
import os
import sys

def event(stream, state):
    if state in {"sensitive", "nil", "clear"}:
        return None
    data = stream.read(24 * 1024 + 1)
    if not data or len(data) > 24 * 1024:
        return None
    try:
        return {"text": data.decode("utf-8")}
    except UnicodeDecodeError:
        return None

if __name__ == "__main__":
    item = event(sys.stdin.buffer, os.environ.get("CLIPBOARD_STATE", ""))
    if item is not None:
        print(json.dumps(item, ensure_ascii=True), flush=True)
