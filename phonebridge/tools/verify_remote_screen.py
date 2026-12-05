#!/usr/bin/env python3
"""Exercise a user-approved physical S26 screen session over its paired Wi-Fi Direct group."""
import argparse
from array import array
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

from galaxy_usb import usb_serial

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "desktop"))
from PySide6.QtCore import QPoint, Qt
from PySide6.QtTest import QTest
from PySide6.QtWidgets import QApplication
from remote_control import RemotePhones, socket_path
from remote_media import ScreenPlayer

PKG = "dev.localworkbench.phonebridge"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--approve-capture-and-lock", action="store_true", required=True,
                        help="Approve the system screen-sharing prompt for this fixture and put the phone to sleep at the end")
    parser.parse_args()
    usb = ["adb", "-s", usb_serial()]

    def adb(*args):
        return subprocess.run(usb + list(args), text=True, capture_output=True, timeout=10)

    def state():
        data = adb("exec-out", "run-as", PKG + ".test", "cat", "cache/remote-screen-fixture.json")
        try:
            return json.loads(data.stdout)
        except ValueError:
            return {}

    def list_sessions():
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(3)
            client.connect(socket_path())
            client.sendall(b'{"op":"list"}\n')
            return json.loads(client.makefile("rb").readline())["phones"]

    def focus():
        window = adb("shell", "dumpsys", "window").stdout
        return "\n".join(s for s in window.splitlines() if "mCurrentFocus=" in s or "mFocusedApp=" in s)

    def nodes(owned_focus):
        current = focus()
        if owned_focus not in current:
            return []
        raw = adb("exec-out", "uiautomator", "dump", "/dev/tty").stdout
        if "<hierarchy" not in raw or "</hierarchy>" not in raw or focus() != current:
            return []
        root = ET.fromstring(raw[raw.index("<hierarchy"):raw.index("</hierarchy>") + 12])
        return list(root.iter("node"))

    def tap(node):
        x, y, r, b = map(int, re.findall(r"\d+", node.get("bounds", "")))
        adb("shell", "input", "tap", str((x+r)//2), str((y+b)//2))

    def approve_projection():
        current = focus()
        if "com.android.systemui/" not in current or "MediaProjection" not in current:
            return False
        items = nodes("com.android.systemui/")
        if not any("PhoneBridge" in n.get("text", "") for n in items):
            return False
        for n in items:
            if n.get("text", "").lower() in ("start now", "start", "share screen", "allow"):
                # uiautomator has released its temporary inspection connection.
                time.sleep(1)
                tap(n)
                return True
        return False

    model = adb("shell", "getprop", "ro.product.model").stdout.strip()
    original = {p["id"] for p in list_sessions()}
    assert "ScreenInputService" in adb("shell", "settings", "get", "secure", "enabled_accessibility_services").stdout, "Enable PhoneBridge remote input first"
    assert "android.permission.RECORD_AUDIO: granted=true" in adb("shell", "dumpsys", "package", PKG).stdout, "Grant PhoneBridge playback audio first"
    android = adb("shell","am","start","-W","-f","0x10008000","-a",PKG+".SCREEN","-n",PKG+"/.MainActivity")
    assert "Status: ok" in android.stdout
    app = QApplication([])
    windows = RemotePhones()
    received = {"videoPackets": 0, "audioPackets": 0, "tonePeak": 0}
    original_feed = ScreenPlayer.feed

    def watch_media(player, kind, data):
        if kind in (b"K", b"V"):
            received["videoPackets"] += 1
        elif kind == b"A":
            received["audioPackets"] += 1
            samples = array("h")
            samples.frombytes(data[:len(data)//2*2])
            received["tonePeak"] = max(received["tonePeak"], max(map(abs, samples), default=0))
        original_feed(player, kind, data)

    def wait(seconds, message, predicate):
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            app.processEvents()
            result = predicate()
            if result:
                return result
            time.sleep(.015)
        raise TimeoutError(message)

    slept = False
    phone = None
    try:
        ScreenPlayer.feed = watch_media
        def controls():
            items = nodes(PKG + "/")
            share = next((n for n in items if n.get("text") == "Share screen" and n.get("enabled") == "true"), None)
            if share is None:
                return None
            return [next(n for n in items if n.get("content-desc") == title) for title in ("Playback audio", "Remote input")] + [share]
        switches = wait(65, "The paired phone was unavailable", controls)
        # A fresh activity starts with both per-session switches off. Release the temporary
        # UI inspection connection before Android rebinds the real accessibility service.
        time.sleep(1.3)
        for control in switches:
            tap(control)
            time.sleep(.45)
        wait(25, "Android did not show the PhoneBridge projection grant", approve_projection)
        def new_phone():
            shares = [p for p in list_sessions() if p["id"] not in original and p.get("model", p["name"]) == model and not p["open"]]
            return shares[0] if len(shares) == 1 else None
        phone = wait(15, "Phone did not authenticate at the screen endpoint", new_phone)
        adb("shell", "run-as", PKG + ".test", "rm", "-f", "cache/remote-screen-fixture.json")
        launched = adb("shell", "am", "start", "-W", "-n", PKG + ".test/" + PKG + ".ScreenFixtureActivity")
        assert "Status: ok" in launched.stdout, launched.stdout
        fixture = wait(8, "Synthetic phone UI unavailable", lambda: state() or None)
        windows.update_phones([phone], "")
        windows.open_selected()
        window = windows.windows[phone["id"]]
        try:
            wait(15, "No interactive decoded frame", lambda: window.screen.interactive and not window.screen.image.isNull())
        except TimeoutError:
            print("Screen status:", window.statusBar().currentMessage(), window.info, received, flush=True)
            raise
        print("Decoded", window.screen.image.width(), "x", window.screen.image.height(), "with", window.player.decoder, flush=True)
        for target in ("button", "field"):
            area = window.screen.area()
            x, y = fixture[target]
            QTest.mouseClick(window.screen, Qt.MouseButton.LeftButton, pos=QPoint(round(area.left()+area.width()*x),
                                                                                   round(area.top()+area.height()*y)))
            QTest.qWait(225)
        QTest.keyClicks(window.screen, "PhoneBridge42", delay=20)
        wait(12, "Phone did not receive the desktop tap and keyboard text", lambda: state().get("tap") and state().get("typed"))
        wait(8, "No audible generated playback signal", lambda: received["tonePeak"] > 20)
        assert window.player.audio and not window.player.audio_error
        result = {**received, "decoder": window.player.decoder, "width": window.screen.image.width(),
                  "height": window.screen.image.height(), "touch": True, "keyboard": True}
        assert PKG + ".test/" in focus(), "The phone left the synthetic test surface"
        adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
        slept = True
        wait(8, "Desktop still showing phone after screen off", lambda: window.ended and window.screen.image.isNull())
        assert all(p["id"] != phone["id"] for p in list_sessions())
        result["physicalScreenOffEndedSession"] = True
        print(json.dumps(result, indent=2))
    finally:
        ScreenPlayer.feed = original_feed
        windows.shutdown()
        if slept:
            adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb("shell", "am", "force-stop", PKG + ".test")
        if phone and any(p["id"] == phone["id"] and not p["open"] for p in list_sessions()):
            with socket.socket(socket.AF_UNIX) as pending:
                pending.connect(socket_path())
                pending.sendall((json.dumps({"op": "attach", "id": phone["id"]}) + "\n").encode())
                pending.settimeout(3)
                pending.recv(4)



if __name__ == "__main__":
    main()
