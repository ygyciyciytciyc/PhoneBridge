"""Send the desktop importer's actual frames through the signed Companion fixture on the USB Galaxy."""
import asyncio
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import uuid

from galaxy_usb import usb_serial

ROOT = Path(__file__).resolve().parents[2]
PACKAGE = "dev.localworkbench.phonebridge"


async def desktop_frames(path):
    spec = importlib.util.spec_from_file_location("phonebridge_client", ROOT / "quickshell/CallApp/phonebridge_client.py")
    client = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(client)
    frames = []

    async def capture(frame):
        frames.append(frame)
        return {"ok": True}

    client.call = capture
    await client.import_spam_file(path.as_uri())
    return json.dumps(frames).encode()


def main():
    adb = ["adb", "-s", usb_serial()]
    token = str(uuid.uuid4())
    target = f"cache/desktop-spam-{token}.json"
    with tempfile.TemporaryDirectory() as work:
        path = Path(work) / f"phonebridge-qa-{token}.txt"
        path.write_text("+12025550183\n+12025550184\n" * 2500)
        payload = asyncio.run(desktop_frames(path))
    try:
        subprocess.run(adb + ["shell", "-T", "run-as", PACKAGE, "tee", target], input=payload,
                       stdout=subprocess.DEVNULL, check=True, timeout=15)
        output = subprocess.check_output(adb + ["shell", "am", "instrument", "-w", "-r",
            "-e", "spamDialer", "true", "-e", "desktopSpamFixture", token,
            "-e", "class", PACKAGE + ".SpamDialerDeviceTest",
            PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"], text=True, timeout=45)
        if "Two desktop-generated numbers committed on the handset" not in output or "OK (1 test)" not in output:
            raise RuntimeError("USB import fixture was skipped or failed. Run with the paired desktop client disconnected.\n" + output)
        print("Desktop importer → USB ADB → signed Companion → Phone passed. Two chunks, two distinct numbers and source removal verified.")
    finally:
        subprocess.run(adb + ["shell", "run-as", PACKAGE, "rm", "-f", target], check=True, timeout=10)


if __name__ == "__main__":
    main()
