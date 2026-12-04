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
    from PySide6.QtCore import QLibraryInfo, QMetaObject, QMimeData, QPointF, Qt, QTimer, QUrl
    from PySide6.QtGui import QDragEnterEvent, QDragMoveEvent, QDropEvent, QGuiApplication, QWindow
    from PySide6.QtQml import QQmlApplicationEngine, QQmlComponent, QQmlEngine, QQmlExpression
    from PySide6.QtQuick import QQuickWindow
    from PySide6.QtWidgets import QApplication, QGroupBox, QProgressBar, QPushButton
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

    def state(phase, done, calls=None, total=1000, armed=True, notices=None):
        send("state", {"connected": True, "calls": calls or [], "desktop": {"nativeMedia": True, "callsArmed": armed},
                       "notifications": notices or [],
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
        main, = [w for w in QGuiApplication.topLevelWindows() if isinstance(w, QQuickWindow)
                 and w.objectName() == "companion-window"]

        def find(window, name):
            items = [window.contentItem()]
            while items:
                item = items.pop()
                if item.objectName() == name or item.inherits(name):
                    return item
                items.extend(item.childItems())
            raise AssertionError(name)

        def fallback():
            return next((w for w in QApplication.topLevelWidgets()
                         if w.windowTitle() == "PhoneBridge notifications" and w.isVisible()), None)

        def fallback_row(title):
            window = fallback()
            return window and next((g for g in window.findChildren(QGroupBox)
                                    if g.title() == title and g.isVisible()), None)

        def requested(kind, call_id):
            return any(c.get("type") == "call." + kind and c["payload"]["callId"] == call_id for c in commands)

        wait(lambda: any(c["op"] == "directory" for c in commands), "initial subscription")
        assert subscribers and commands[0] == {"op": "subscribe", "role": "widget"}
        assert not main.isVisible() and not fallback(), "background or historical result popped up"

        secondary = subprocess.Popen([sys.executable, "-B", str(ROOT / "desktop/app.py"), "--sharing"])
        wait(lambda: secondary.poll() is not None, "second launch did not return")
        assert secondary.returncode == 0
        wait(main.isVisible, "second launch did not present the original window")
        sharing = find(main, "sharing-file-limit")
        assert sharing.property("visible") and len(subscribers) == 1
        for button in ("nav-keypad", "nav-contacts", "nav-recents", "nav-voicemail", "nav-messages", "nav-settings", "nav-sharing"):
            assert QMetaObject.invokeMethod(find(main, button), "clicked")
        assert sharing.property("visible")
        QMetaObject.invokeMethod(find(main,"nav-settings"),"clicked")
        QMetaObject.invokeMethod(find(main,"settings-sharing"),"clicked")
        send("state", {"connected":False, "sharing":{"engine":"enhanced","phase":"Idle",
             "phones":[{"id":"test-phone","name":"Fixture phone"}]}})
        drop = find(main,"QQuickDropArea")
        wait(lambda: drop.isVisible() and drop.isEnabled(), "file drop area for the available phone")
        point=drop.mapToScene(QPointF(drop.width()/2,drop.height()/2))
        urls=[QUrl.fromLocalFile(str(work/f)) for f in ("one file.bin","another#.bin")]
        mime=QMimeData()
        mime.setUrls(urls)
        drag=(Qt.DropAction.CopyAction,mime,Qt.MouseButton.LeftButton,Qt.KeyboardModifier.NoModifier)
        for event_type in (QDragEnterEvent,QDragMoveEvent,QDropEvent):
            event=event_type(point,*drag)
            QApplication.sendEvent(main,event)
            assert event.isAccepted(),event_type
        wait(lambda:any(c["op"]=="files.send" for c in commands), "desktop accepted the file URLs")
        request=next(c["payload"] for c in commands if c["op"]=="files.send")
        assert request["phone"]=="test-phone" and [QUrl(u).toLocalFile() for u in request["urls"]]==[u.toLocalFile() for u in urls]
        main.close()
        assert not main.isVisible()

        incoming = {"id": "ring", "state": "INCOMING", "contactName": "Test caller", "direction": "incoming",
                    "videoState": "video", "capabilities": ["answer", "answer.video", "reject"]}
        state("Receiving", 0, [incoming], total=-1)
        wait(lambda: fallback_row("Incoming video call") and fallback_row("Receiving 2 files"), "plain Qt fallback")
        bar = fallback_row("Receiving 2 files").findChild(QProgressBar)
        assert bar.maximum() == 0 and not main.isVisible()
        buttons = fallback_row("Incoming video call").findChildren(QPushButton)
        next(b for b in buttons if b.text() == "Decline").click()
        wait(lambda: requested("reject", "ring"), "fallback call action")
        state("Receiving", 430, [incoming])
        wait(lambda: bar.value() == 43, "fallback progress")
        notice = {"id": "notice", "app": "Test app", "title": "Synthetic phone message", "text": "Test <text> & more"}
        send("notices", [notice])
        wait(lambda: fallback_row(notice["title"]), "mirrored notice without a server")
        fallback().close()
        state("Receiving", 600, [incoming], notices=[notice])
        send("state", {"connected": False})
        wait(lambda: not fallback(), "fallback dismissal")
        assert not main.isVisible()

        log = work / "desktop-alerts"
        def events():
            return [json.loads(row) for row in log.read_text().splitlines()] if log.exists() else []

        def alerts(title=None):
            return [row for row in events() if "title" in row and (title is None or row["title"] == title)]

        def latest(title):
            rows = alerts(title)
            return rows[-1] if rows else {}

        def ipc(method, *args):
            subprocess.run(["gdbus", "call", "--session", "--dest", "org.freedesktop.Notifications",
                            "--object-path", "/org/freedesktop/Notifications", "--method", "org.phonebridge.Test." + method,
                            *args], check=True, stdout=subprocess.DEVNULL)

        def click(row, name="default"):
            ipc("Click", str(row["id"]), name)

        def recorder(caps="actions body body-markup"):
            return subprocess.Popen([sys.executable, "-B", str(Path(__file__).with_name("notification_server.py")), str(log)],
                                    env=dict(os.environ, TEST_NOTIFY_CAPS=caps))

        receiver = recorder()
        try:
            outgoing = {"id": "dial", "state": "DIALING", "contactName": "Outgoing test", "direction": "outgoing",
                        "capabilities": ["hangup"]}
            state("Sending", 210, [outgoing, incoming])
            send("present", {"id": "ring"})
            wait(lambda: latest("Sending 2 files").get("percent") == 21 and latest("Incoming video call")
                 and latest("Outgoing voice call"), "native call waiting and transfer")
            incoming_row, outgoing_row = latest("Incoming video call"), latest("Outgoing voice call")
            assert incoming_row["id"] != outgoing_row["id"] and not fallback() and not main.isVisible()
            assert incoming_row["body"] == "Test caller" and "reject" in incoming_row["actions"]
            assert not any(c["op"] == "presented" for c in commands), "posting a banner claimed handset takeover"
            click(incoming_row, "answer")
            wait(lambda: requested("answer", "ring"), "native answer routing")
            assert next(c["payload"] for c in commands if c.get("type") == "call.answer")["receiveVideo"] is True
            click(outgoing_row, "hangup")
            wait(lambda: requested("hangup", "dial"), "native outgoing cancel")
            assert not main.isVisible()

            click(incoming_row)
            wait(lambda: main.isVisible() and main.property("callPage") and main.property("paintedCall") == "ring",
                 "activation of the matching full call controls")
            send("present", {"id": "ring"})
            wait(lambda: {"op": "presented", "payload": {"callId": "ring"}} in commands, "visible-call acknowledgment")
            assert find(main, "answer").property("visible")
            other = QWindow()
            other.show()
            other.requestActivate()
            wait(other.isActive, "another window took focus")
            before = sum(c["op"] == "presented" for c in commands)
            send("present", {"id": "ring"})
            elapsed = []
            QTimer.singleShot(150, lambda: elapsed.append(True))
            wait(lambda: elapsed, "background handoff check")
            assert sum(c["op"] == "presented" for c in commands) == before
            main.close()
            other.close()

            active = {**incoming, "state": "ACTIVE", "videoState": "voice", "capabilities": ["hold", "hangup"]}
            state("Sending", 810, [active])
            wait(lambda: latest("Sending 2 files").get("percent") == 81 and latest("Voice call in progress"), "active updates")
            assert latest("Voice call in progress")["id"] == incoming_row["id"]
            assert latest("Call ended")["id"] == outgoing_row["id"]
            transfer = latest("Sending 2 files")
            assert transfer["id"] == transfer["replaces"] and "Wi-Fi Direct" in transfer["body"] and "bit/s" in transfer["body"]
            click(transfer, "cancel")
            wait(lambda: any(c["op"] == "files.cancelSend" for c in commands), "transfer cancellation action")
            click(transfer)
            wait(lambda: main.isVisible() and sharing.property("visible"), "transfer opened Sharing")
            main.close()

            hold = {**active, "state": "HOLDING", "capabilities": ["resume", "hangup"]}
            state("Sent", 1000, [hold])
            wait(lambda: latest("Sent 2 files") and latest("Call on hold"), "completion and held call")
            assert latest("Sent 2 files")["id"] == transfer["id"] and latest("Sent 2 files")["timeout"] > 0
            assert "cancel" not in latest("Sent 2 files")["actions"]
            click(latest("Call on hold"), "resume")
            wait(lambda: requested("resume", "ring"), "resume action")
            upgrade = {**active, "capabilities": ["video.accept", "video.reject", "hangup"]}
            state("Sent", 1000, [upgrade])
            wait(lambda: latest("Switch to a video call?"), "video upgrade request")
            click(latest("Switch to a video call?"), "video.accept")
            wait(lambda: requested("video.accept", "ring"), "video upgrade action")
            state("Sent", 1000, [{**active, "videoRequestedAt": 1}])
            wait(lambda: latest("Video request sent"), "outgoing video request")
            state("Sent", 1000, [incoming], armed=False)
            wait(lambda: latest("Incoming video call").get("actions") == ["default", "Open call"], "deferred controls")
            before = len([c for c in commands if c.get("type") == "call.answer"])
            # Simulate a click that raced with withdrawal of the Answer action.
            click(incoming_row, "answer")
            state("Sent", 1000, [{**incoming, "protected": True}])
            wait(lambda: latest("Incoming video call").get("body") == "Continue on your phone", "protected call privacy")
            assert latest("Incoming video call")["actions"] == ["default", "Open call"]
            assert len([c for c in commands if c.get("type") == "call.answer"]) == before

            # Initial state snapshots can contain an entire Android notification history.
            state("Sent", 1000, notices=[notice])
            send("notices", [notice, {**notice, "id": "new", "title": "New phone message"}])
            wait(lambda: latest("New phone message"), "new mirrored alert")
            assert not latest(notice["title"]) and "&lt;text&gt;" in latest("New phone message")["body"]
            edited = {**notice, "id": "new", "title": "New phone message", "text": "Edited text"}
            send("notices", [notice, edited])
            send("notices", [notice, edited])
            wait(lambda: "Edited text" in latest("New phone message")["body"], "mirrored update")
            rows = alerts("New phone message")
            assert len(rows) == 2 and rows[0]["id"] == rows[1]["id"]
            click(rows[-1])
            wait(lambda: main.isVisible() and not main.property("callPage"), "message activation")
            assert find(main, "nav-messages").property("current")
            assert QMetaObject.invokeMethod(find(main, "open-previews"), "clicked")
            assert QMetaObject.invokeMethod(find(main, "play-incoming-voice"), "clicked")
            wait(lambda: latest("Incoming voice call").get("body") == "Alex Chen", "preview on the native service")
            main.close()
            click(latest("Incoming voice call"), "answer")
            wait(lambda: latest("Voice call in progress").get("body") == "Alex Chen", "preview answer")
            click(latest("Voice call in progress"), "hangup")
            assert not main.isVisible()
            contact_view = find(main, "open-previews")
            while contact_view.metaObject().indexOfProperty("due") < 0:
                contact_view = contact_view.parentItem()
            schedule = QQmlExpression(QQmlEngine.contextForObject(contact_view), contact_view,
                                      'book.schedule({name: "Fixture contact", number: "+12025550123"}, 0)')
            schedule.evaluate()
            assert not schedule.hasError(), schedule.error().toString()
            wait(lambda: latest("Call reminder").get("body") == "Fixture contact", "reminder while window is closed")
            assert not main.isVisible()
            click(latest("Call reminder"))
            wait(lambda: main.isVisible() and contact_view.property("page") == "quick", "reminder activation")
            main.close()
            send("notices", [])
            wait(lambda: {"closed": rows[-1]["id"]} in events(), "phone withdrawal")

            state("Receiving", 230)
            wait(lambda: latest("Receiving 2 files").get("percent") == 23, "second transfer")
            ipc("Dismiss", str(latest("Receiving 2 files")["id"]))
            state("Receiving", 450)
            state("Cancelled", 450)
            wait(lambda: latest("Transfer cancelled"), "final outcome after dismiss")
            assert not any(row["percent"] == 45 for row in alerts("Receiving 2 files"))
            state("Sending", 0)
            state("Failed", 0)
            wait(lambda: latest("Transfer failed"), "failed transfer")
            state("Receiving", 88)
            wait(lambda: latest("Receiving 2 files").get("percent") == 8, "new transfer after failure")

            # A replaced notifier owns a new ID namespace and may support fewer features.
            receiver.terminate()
            receiver.wait(timeout=4)
            wait(lambda: fallback_row("Receiving 2 files"), "server disappearance during a transfer")
            receiver = recorder("body")
            wait(lambda: not fallback() and len([n for n in alerts("Receiving 2 files") if n["percent"] == 8]) >= 2,
                 "server replacement")
            row = latest("Receiving 2 files")
            assert row["actions"] == [] and row["replaces"] == 0
            start = len(events())
            state("Received", 1000)
            wait(lambda: latest("Received 2 files"), "replacement server completion")
            assert not main.isVisible() and not fallback()
            final_id = latest("Received 2 files")["id"]
            wait(lambda: {"closed": final_id} in events()[start:], "terminal notification expiry")
            final_count = len(alerts("Received 2 files"))
            state("Received", 1000)
            send("notices", [notice])
            wait(lambda: latest(notice["title"]), "session processed the follow-up snapshot")
            assert len(alerts("Received 2 files")) == final_count
            receiver.terminate()
            receiver.wait(timeout=4)
            wait(lambda: fallback_row(notice["title"]), "notifier lost with a mirrored alert")
            receiver = recorder("")
            summary = notice["title"] + " · Test app · " + notice["text"]
            wait(lambda: not fallback() and latest(summary), "summary-only server received plain text")
            assert latest(summary)["body"] == ""
            ipc("RejectNext")
            send("notices", [notice, {**notice, "id": "blocked"}])
            wait(lambda: {"declined": True} in events(), "desktop declined notification")
            assert not fallback() and not main.isVisible(), "desktop notification policy bypassed"

        finally:
            receiver.terminate()
            receiver.wait(timeout=4)
        print("PASS background and single-instance navigation, native calls and actions, previews and phone alerts, "
              "simultaneous transfers, dismissal, service replacement and plain Qt fallback")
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
        for key in ("HYPRLAND_INSTANCE_SIGNATURE", "SWAYSOCK", "DISPLAY", "WAYLAND_DISPLAY"):
            env.pop(key, None)
        for key in ("CONFIG", "CACHE", "DATA", "STATE"):
            env["XDG_" + key + "_HOME"] = str(Path(directory) / key.lower())
        sys.exit(subprocess.call(["dbus-run-session", "--config-file", str(bus_config), "--",
                                  sys.executable, "-B", __file__, directory], env=env))
