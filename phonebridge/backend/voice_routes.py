"""Pin one phone's native WirePlumber HFP streams to selected PC audio devices."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

MARKER = "# Managed by PhoneBridge for a paired phone's call audio.\n"


def command(*args):
    return subprocess.check_output(args, text=True, timeout=18).strip()


def audio_node(kind, name, phone):
    entries = json.loads(command("pactl", "-f", "json", "list", kind))
    for node in entries:
        if node["name"] != name or name.endswith(".monitor"):
            continue
        if phone in name.upper().replace("_", ":"):
            raise ValueError("Choose a PC device, not the phone's own audio stream")
        ports = {p["name"]: p.get("availability") for p in node.get("ports", [])}
        if ports.get(node.get("active_port")) == "not available":
            raise ValueError("The selected audio port is unplugged")
        return name
    raise ValueError("Selected audio device is unavailable")


def rules(phone, microphone, output):
    # These are the remote gateway's native streams. A phone 'output' consumes the PC mic.
    entries = []
    for prefix, target in (("bluez_output", microphone), ("bluez_input", output)):
        entries.append({
            "matches": [{"api.bluez5.profile": "headset-audio-gateway",
                         "node.name": "~" + re.escape(prefix + "." + phone.replace(":", "_")) + r"\.[0-9]+$"}],
            "actions": {"update-props": {"target.object": target, "node.dont-fallback": True,
                                         "node.dont-move": True, "node.linger": True}}
        })
    return MARKER + "monitor.bluez.rules = " + json.dumps(entries, indent=2) + "\n"


def write_atomic(path, data):
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as handle:
        temp = Path(handle.name)
        try:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        except BaseException:
            temp.unlink(missing_ok=True)
            raise
    try:
        temp.replace(path)
    finally:
        temp.unlink(missing_ok=True)


def apply(phone, microphone, output, remove):
    if not re.fullmatch(r"(?:[0-9A-F]{2}:){5}[0-9A-F]{2}", phone):
        raise ValueError("Use the paired phone's Bluetooth address")
    config = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    path = config / "wireplumber/wireplumber.conf.d" / ("89-phonebridge-voice-" + phone.replace(":", "").lower() + ".conf")
    if path.is_symlink():
        raise ValueError("The voice rule path is a symbolic link")
    previous = path.read_text() if path.exists() else None
    if previous is not None and not previous.startswith(MARKER):
        raise ValueError("The existing audio rule was not created by PhoneBridge")
    desired = None
    if not remove:
        info = command("bluetoothctl", "info", phone)
        if not re.search(r"^\s*Paired: yes$", info, re.M) or "0000111f-0000-1000-8000-00805f9b34fb" not in info:
            raise ValueError("Pair the phone's hands-free profile before configuring audio")
        desired = rules(phone, audio_node("sources", microphone, phone), audio_node("sinks", output, phone))
    if desired == previous:
        return
    if json.loads(command("companionctl", "status")).get("activeCalls") != 0:
        raise ValueError("Finish the call before changing the voice devices")
    path.parent.mkdir(parents=True, exist_ok=True)
    if desired is None:
        path.unlink()
    else:
        write_atomic(path, desired)
    try:
        command("systemctl", "--user", "restart", "wireplumber.service")
    except (OSError, subprocess.SubprocessError):
        if previous is None:
            path.unlink(missing_ok=True)
        else:
            write_atomic(path, previous)
        subprocess.run(["systemctl", "--user", "restart", "wireplumber.service"], timeout=18, check=False)
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phone", required=True, help="Paired phone Bluetooth address")
    parser.add_argument("--input", help="PC microphone node from pactl list short sources")
    parser.add_argument("--output", help="PC playback node from pactl list short sinks")
    parser.add_argument("--remove", action="store_true", help="Remove this phone's rule")
    args = parser.parse_args()
    if args.remove and (args.input or args.output) or not args.remove and not (args.input and args.output):
        parser.error("Choose both an input and an output, or use --remove")
    try:
        apply(args.phone.upper(), args.input, args.output, args.remove)
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, str(error) + "\n")
