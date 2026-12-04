"""Hold reversible PipeWire default-device and per-stream changes for the native daemon."""
import json
import os
import select
import subprocess
import sys
import tempfile
from pathlib import Path

ROUTES = {"input": ("Audio/Source", "source"), "output": ("Audio/Sink", "sink")}


def command(*args):
    return subprocess.run(args, check=True, timeout=2, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, text=True).stdout


def same(left, right):
    if isinstance(left, list) and isinstance(right, list):
        return len(left) == len(right) and all(abs(a - b) < 0.00001 for a, b in zip(left, right))
    return left == right


class AudioSettings:
    def __init__(self, path):
        self.path = path
        self.held = json.loads(path.read_text()) if path.exists() else {}
        self.overridden = set()

    def save(self):
        if not self.held:
            self.path.unlink(missing_ok=True)
            return
        with tempfile.NamedTemporaryFile(dir=self.path.parent, mode="w", delete=False) as f:
            json.dump(self.held, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(f.name, self.path)

    def reconcile(self, policy):
        if not (policy or self.held):
            self.overridden.clear()
            return
        graph = json.loads(command("pw-dump", "-N"))
        nodes = [item for item in graph if item["type"].endswith(":Node")]
        core = next(item for item in graph if item["type"].endswith(":Core"))
        cookie = core["info"]["cookie"]
        # A server restart can reuse numeric IDs and object serials.
        metadata = next((o for o in graph if o["type"].endswith(":Metadata") and
                         o.get("props", {}).get("metadata.name") == "default"), None)
        available, desired, requested = {}, {}, set()
        if metadata is not None:
            entries = {m["key"]: m.get("value") for m in metadata.get("metadata", ()) if m["subject"] == 0}
            for field, (media_class, kind) in ROUTES.items():
                key = "default.configured.audio." + kind
                value = entries.get(key)
                if isinstance(value, str):
                    value = json.loads(value)
                available[field] = (value, lambda v, k=key: self.route(k, v))
                target = policy.get(field)
                if target:
                    requested.add(field)
                    if any(n["info"]["props"].get("media.class") == media_class and
                           n["info"]["props"].get("node.name") == target for n in nodes):
                        desired[field] = {"name": target}
        for node in nodes:
            info = node["info"]
            props = info["props"]
            if props.get("media.class") != "Stream/Output/Audio" or "object.serial" not in props:
                continue
            volumes = next((p["channelVolumes"] for p in info.get("params", {}).get("Props", ())
                            if p.get("channelVolumes")), None)
            if volumes is None:
                continue
            key = f"stream/{cookie}/{props['object.serial']}"
            available[key] = (volumes, lambda v, i=node["id"]: self.volume(i, v))
            programs = {props.get(k) for k in ("application.id", "application.name", "application.process.binary")}
            percentages = [p for app, p in policy.get("duck", {}).items() if app in programs]
            if percentages:
                requested.add(key)
                original = self.held.get(key, {}).get("before", volumes)
                desired[key] = [v * min(percentages) / 100 for v in original]
        self.overridden.intersection_update(requested)
        for key in set(self.held) | set(desired):
            held = self.held.get(key)
            if key not in available:
                if key in ROUTES:  # Wait for WirePlumber to return.
                    continue
                self.held.pop(key, None)
                self.save()
                continue
            current, apply = available[key]
            if held and not same(current, held["applied"]):
                # A user or another application took control of this setting.
                self.held.pop(key)
                if key in requested:
                    self.overridden.add(key)
                self.save()
                continue
            if key in self.overridden:
                continue
            if key not in desired:
                if held:
                    apply(held["before"])
                    self.held.pop(key)
                    self.save()
            elif not same(current, desired[key]):
                self.held[key] = {"before": held["before"] if held else current, "applied": desired[key]}
                self.save()
                try:
                    apply(desired[key])
                except (OSError, subprocess.SubprocessError):
                    if held:
                        self.held[key] = held
                    else:
                        self.held.pop(key)
                    self.save()
                    raise

    @staticmethod
    def volume(node, volumes):
        command("pw-cli", "set-param", str(node), "Props", json.dumps({"channelVolumes": volumes}))

    @staticmethod
    def route(key, value):
        if value is None:
            command("pw-metadata", "-n", "default", "-d", "0", key)
        else:
            command("pw-metadata", "-n", "default", "0", key, json.dumps(value, separators=(",", ":")), "Spa:String:JSON")


def run(path):
    audio = AudioSettings(path)
    policy, pending, last_error = {}, b"", None

    def reconcile():
        nonlocal last_error
        try:
            audio.reconcile(policy)
            error = ""
        except (OSError, ValueError, KeyError, StopIteration, subprocess.SubprocessError) as exc:
            error = "PipeWire settings unavailable: " + type(exc).__name__
        if error != last_error:
            print(json.dumps({"ok": not error, "reason": error}), flush=True)
            last_error = error

    # Restore any interrupted session before taking ownership for a new call.
    reconcile()
    try:
        while True:
            ready, _, _ = select.select([sys.stdin], [], [], 0.7 if policy or audio.held else None)
            if ready:
                data = os.read(sys.stdin.fileno(), 65536)
                if not data:
                    break
                pending += data
                while b"\n" in pending:
                    line, pending = pending.split(b"\n", 1)
                    policy = json.loads(line)
            reconcile()
    finally:
        policy = {}
        reconcile()


if __name__ == "__main__":
    run(Path(sys.argv[1]))
