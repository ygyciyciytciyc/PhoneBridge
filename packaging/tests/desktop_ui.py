"""Run the real desktop launcher and widget helper against a private notification stream."""
import json
import os
from pathlib import Path
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]


def run(work):
    from PySide6.QtCore import QLibraryInfo, QMetaObject, QUrl
    from PySide6.QtGui import QGuiApplication
    from PySide6.QtQml import QQmlApplicationEngine, QQmlComponent
    from PySide6.QtQuick import QQuickWindow
    from PySide6.QtWidgets import QApplication
    sys.path.insert(0, str(ROOT / "desktop"))
    import app

    initial = {"phase": "Sent", "transferredBytes": 80, "totalBytes": 80, "fileCount": 1}
    subscribers = []
    commands = []
    socket_dir = work / "phonebridge"
    socket_dir.mkdir()

    class Client(socketserver.StreamRequestHandler):
        def handle(self):
            request = json.loads(self.rfile.readline())
            commands.append(request)
            if request["op"] == "subscribe":
                subscribers.append(self.wfile)
                self.wfile.write(event("state", {"connected": True, "sharing": initial}))
                self.rfile.readline()
            else:
                self.wfile.write(b'{"ok":true}\n')

    def event(kind, data):
        return (json.dumps({"event": kind, "data": data}) + "\n").encode()

    def qt_only_engine():
        imports = work / "qt-imports"
        imports.mkdir()
        system = Path(QLibraryInfo.path(QLibraryInfo.LibraryPath.QmlImportsPath))
        for module in system.glob("Qt*"):
            (imports / module.name).symlink_to(module)
        engine = QQmlApplicationEngine()
        engine.setImportPathList([str(imports), "qrc:/qt/qml", "qrc:/qt-project.org/imports"])
        probe = QQmlComponent(engine)
        probe.setData(b"import Quickshell\nimport QtQml\nQtObject {}", QUrl())
        assert any('module "Quickshell" is not installed' in e.description() for e in probe.errors())
        return engine

    def send(kind, data):
        subscribers[-1].write(event(kind, data))

    def state(phase, done, calls=None, total=1000):
        send("state", {"connected": True, "calls": calls or [], "desktop": {"nativeMedia": True},
                       "sharing": {"phase": phase, "fileCount": 2, "transferredBytes": done,
                                   "totalBytes": total, "bitsPerSecond": 840000, "method": "Wi-Fi Direct",
                                   "canCancel": phase == "Sending"}})

    def wait(predicate, label):
        limit = time.monotonic() + 10
        while time.monotonic() < limit:
            QApplication.processEvents()
            if predicate():
                return
            time.sleep(.015)
        raise AssertionError(label)

    def check(_):
        windows = {w.objectName(): w for w in QGuiApplication.topLevelWindows() if isinstance(w, QQuickWindow)}
        main, activity = windows["companion-window"], windows["activity-window"]
        def find(window, name):
            items = [window.contentItem()]
            while items:
                item = items.pop()
                if item.objectName() == name:
                    return item
                items.extend(item.childItems())
            raise AssertionError(name)
        note = find(activity, "transfer-notice")
        wait(lambda: any(c["op"] == "directory" for c in commands), "initial subscription")
        assert subscribers and commands[0] == {"op": "subscribe", "role": "widget"}
        assert not main.isVisible() and not activity.isVisible(), "background or historical result popped up"

        secondary = subprocess.Popen([sys.executable, "-B", str(ROOT / "desktop/app.py"), "--sharing"])
        wait(lambda: secondary.poll() is not None, "second launch did not return")
        assert secondary.returncode == 0
        wait(main.isVisible, "second launch did not present the original window")
        sharing = find(main, "sharing-file-limit")
        assert sharing.property("visible") and len(subscribers) == 1
        for button in ("nav-keypad", "nav-contacts", "nav-recents", "nav-voicemail", "nav-messages", "nav-settings", "nav-sharing"):
            assert QMetaObject.invokeMethod(find(main, button), "clicked")
        assert sharing.property("visible")
        main.close()
        assert not main.isVisible()

        state("Receiving", 0, total=-1)
        wait(activity.isVisible, "background receive did not open a transfer card")
        assert note.property("percent") == -1
        state("Receiving", 430)
        wait(lambda: note.property("percent") == 43, "live progress")
        assert note.property("heading") == "Receiving 2 files"
        state("Received", 1000)
        wait(lambda: note.property("heading") == "Received 2 files", "verified receipt")
        assert note.property("showing")

        incoming = [{"id": "test-call", "state": "INCOMING", "contactName": "Test caller",
                     "direction": "incoming", "capabilities": ["answer", "reject"]}]
        state("Sending", 250, incoming)
        send("present", {"id": "test-call"})
        wait(lambda: {"op": "presented", "payload": {"callId": "test-call"}} in commands, "visible-call acknowledgment")
        answer = find(activity, "answer")
        assert answer.property("visible") and note.property("showing")
        assert QMetaObject.invokeMethod(answer, "clicked")
        wait(lambda: any(c.get("type") == "call.answer" for c in commands), "answer routing")

        state("Cancelled", 250)
        wait(lambda: note.property("phase") == "Cancelled", "cancellation")
        wait(lambda: not activity.isVisible(), "terminal card timed out")
        state("Cancelled", 250)
        QApplication.processEvents()
        assert not activity.isVisible(), "stale terminal replay"
        state("Sending", 0)
        wait(activity.isVisible, "next transfer after cancellation")
        state("Failed", 0)
        wait(lambda: note.property("heading") == "Transfer failed", "failure")
        send("state", {"connected": False})
        wait(lambda: not activity.isVisible(), "disconnected card")
        log = work / "desktop-alerts"
        def alerts():
            return [json.loads(row) for row in log.read_text().splitlines()] if log.exists() else []
        receiver = subprocess.Popen([sys.executable, "-B", str(Path(__file__).with_name("notification_server.py")), str(log)])
        try:
            state("Sending", 210)
            wait(lambda: any(n["percent"] == 21 for n in alerts()), "native progress hint")
            state("Sending", 810)
            wait(lambda: any(n["percent"] == 81 for n in alerts()), "native progress replacement")
            row = alerts()[-1]
            assert "cancel" in row["actions"]
            subprocess.run(["gdbus", "call", "--session", "--dest", "org.freedesktop.Notifications",
                            "--object-path", "/org/freedesktop/Notifications", "--method", "org.phonebridge.Test.Click",
                            str(row["id"]), "cancel"], check=True, stdout=subprocess.DEVNULL)
            wait(lambda: any(c["op"] == "files.cancelSend" for c in commands), "native cancellation action")
            state("Sent", 1000)
            wait(lambda: any(n["title"] == "Sent 2 files" for n in alerts()), "native completion")
            rows = alerts()
            assert len({n["id"] for n in rows}) == 1 and rows[-1]["timeout"] > 0 and "cancel" not in rows[-1]["actions"]
            assert not activity.isVisible()
            phone_alert = {"id": "test-notice", "app": "Test app", "title": "Synthetic phone message", "text": "Test text"}
            send("notices", [phone_alert])
            send("notices", [phone_alert])
            wait(lambda: any(n["title"] == phone_alert["title"] for n in alerts()), "mirrored phone alert")
            send("notices", [{**phone_alert, "text": "Edited test text"}])
            wait(lambda: any("Edited test text" in n["body"] for n in alerts()), "updated phone alert")
            mirrored = [n for n in alerts() if n["title"] == phone_alert["title"]]
            assert len(mirrored) == 2 and mirrored[0]["id"] == mirrored[1]["id"]
        finally:
            receiver.terminate()
            receiver.wait(timeout=4)
        print("PASS background launch, single instance, navigation, native and fallback transfer updates, calls and mirrored notifications")
        return 0

    with socketserver.ThreadingUnixStreamServer(str(socket_dir / "control.sock"), Client) as server:
        server.daemon_threads = True
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with (patch.object(app, "QQmlApplicationEngine", qt_only_engine), patch.object(QApplication, "exec", check),
                  patch.object(sys, "argv", ["phonebridge-desktop", "--background"])):
                return app.main()
        finally:
            server.shutdown()


if __name__ == "__main__":
    if len(sys.argv) == 2:
        sys.exit(run(Path(sys.argv[1])))
    with tempfile.TemporaryDirectory(prefix="phonebridge-ui-") as directory:
        # The fixture owns its notification service. Exclude host session
        # activators so a test can also exercise the no-service fallback.
        bus_config = Path(directory) / "bus.conf"
        bus_config.write_text('<busconfig><type>session</type><listen>unix:tmpdir=/tmp</listen>'
                              '<policy context="default"><allow own="*"/><allow send_destination="*"/>'
                              '<allow receive_sender="*"/></policy></busconfig>')
        env = dict(os.environ, HOME=directory, XDG_RUNTIME_DIR=directory, QT_QPA_PLATFORM="offscreen",
                   QT_QUICK_BACKEND="software", QT_ACCESSIBILITY="0")
        for key in ("CONFIG", "CACHE", "DATA", "STATE"):
            env["XDG_" + key + "_HOME"] = str(Path(directory) / key.lower())
        sys.exit(subprocess.call(["dbus-run-session", "--config-file", str(bus_config), "--",
                                  sys.executable, "-B", __file__, directory], env=env))
