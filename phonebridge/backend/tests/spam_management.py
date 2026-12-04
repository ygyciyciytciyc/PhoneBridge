"""Exercise the shipped desktop controls, file importer and authenticated daemon route with fictional callers."""
import asyncio
import base64
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import parse_qs, urlparse

import lan

ROOT = Path(__file__).resolve().parents[3]
UI = ROOT / "quickshell/CallApp"


async def bridge_test(tmp):
    lab = lan.Lab(tmp)
    await lab.start()
    try:
        assert not (await lab.local("spam.get"))["ok"]
        invite = parse_qs(urlparse((await lab.local("invite"))["url"]).query)
        await lab.attach(invite["key"][0])
        assert not (await lab.local("spam.get"))["ok"]
        assert await lab.packet("device.capabilities", {"spamManagement": True})
        reader, writer = await lab.watch()
        rule = {"kind": "prefix", "value": "+120255501", "add": True}
        assert (await lab.command("spam.rule", rule))["ok"]
        assert (await lab.command("spam.get", {}))["ok"]
        policy = {"rules": [rule], "options": {"spamMode": "Warn"}, "sources": []}
        assert await lab.packet("spam.state", policy)
        assert await lab.event(reader, "spam.state") == policy
        assert await lab.packet("spam.preview", {"description": "Allow · Risk 0/100"})
        assert (await lab.event(reader, "spam.preview"))["description"].startswith("Allow")
        writer.close()
        await writer.wait_closed()

        spec = importlib.util.spec_from_file_location("phone_client", UI / "phonebridge_client.py")
        client = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(client)
        os.environ["XDG_RUNTIME_DIR"] = str(tmp)
        (tmp / "phonebridge").symlink_to(tmp / "run", target_is_directory=True)
        path = tmp / "Example list.txt"
        path.write_text("+12025550183\n" * 5500)
        task = asyncio.create_task(client.import_spam_file(path.as_uri()))
        received = bytearray()
        upload = None
        while True:
            frame = json.loads(await asyncio.wait_for(lab.ws.recv(), 6))
            op, p = frame["type"], frame["payload"]
            if not op.startswith("spam.import."):
                continue
            if op.endswith(".begin"):
                assert p["name"] == path.name and p["size"] == path.stat().st_size
                upload = p["upload"]
            assert p["upload"] == upload
            if op.endswith(".chunk"):
                assert p["offset"] == len(received)
                received.extend(base64.b64decode(p["data"], validate=True))
            await lab.ws.send(json.dumps(lan.frame("ack", {"ref": frame["id"], "ok": True})))
            if op.endswith(".commit"):
                break
        await task
        assert received == path.read_bytes()
        await lab.ws.close()
    finally:
        await lab.stop()


def ui_test(tmp, runner):
    theme = tmp / "qs/StatusbarApp/BarTheme"
    theme.mkdir(parents=True)
    shutil.copy2(UI.parent / "StatusbarApp/BarTheme/Theme.qml", theme)
    (theme / "qmldir").write_text("module qs.StatusbarApp.BarTheme\nsingleton Theme 1.0 Theme.qml\n")
    for item in ("SpamSettings", "CallButton", "CallIcon", "PhoneText", "PhoneField"):
        shutil.copy2(UI / (item + ".qml"), tmp)
    (tmp / "LivePhoneBridge.qml").write_text("""import QtQuick
QtObject {
    property bool connected: true
    property var capabilities: ({spamManagement: true})
    signal spamEvent(string event, var data)
    property var request
    function send(data) { request = data }
}""")
    (tmp / "tst_spam.qml").write_text("""import QtQuick
import QtTest
TestCase {
    name: "DesktopSpamSettings"; width: 540; height: 520; when: windowShown; visible: true
    LivePhoneBridge { id: bridge }
    SpamSettings { id: panel; anchors.fill: parent; live: bridge }
    function result(op) { bridge.spamEvent("result",{ok:true,operation:op}) }
    function test_screeningAndRules() {
        tryVerify(() => bridge.request?.op === "spam.get")
        bridge.spamEvent("spam.state",{options:{spamMode:"Warn"},rules:[],sources:[]})
        result("spam.get"); verify(panel.ready)
        const toggle = findChild(panel, "spam-blockUnknown")
        verify(toggle.enabled && toggle.visible)
        waitForRendering(panel)
        mouseClick(toggle)
        compare(bridge.request.payload.key,"blockUnknown"); compare(bridge.request.payload.value,true)
        result("spam.option")
        const mode = findChild(panel, "spam-mode")
        mode.activated(1); compare(bridge.request.payload.value,"Block known spam"); result("spam.option")
        panel.section = 1
        findChild(panel,"spam-rule-type").currentIndex = 3
        findChild(panel,"spam-rule-value").text = "+1202???01*"
        waitForRendering(panel)
        mouseClick(findChild(panel,"spam-add-rule"))
        compare(bridge.request.op,"spam.rule"); compare(bridge.request.payload.kind,"wildcard")
        compare(bridge.request.payload.value,"+1202???01*"); result("spam.rule")
        bridge.connected = false; verify(!panel.ready); compare(panel.policy,null)
    }
}""")
    env = dict(os.environ, QT_QPA_PLATFORM="offscreen", QT_QUICK_BACKEND="software", XDG_CACHE_HOME=str(tmp/"cache"))
    subprocess.run([runner, "-input", str(tmp), "-import", str(tmp), "-o", "-,txt"], env=env, check=True, timeout=25)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="phonebridge-spam-") as work:
        base = Path(work)
        asyncio.run(bridge_test(base))
        ui_test(base, sys.argv[2])
