#!/usr/bin/env python3
"""Run the PhoneBridge companion as a regular Linux desktop application."""
import argparse
import os
from pathlib import Path
import sys

from gi.repository import Gio, GLib
from PySide6.QtCore import QLocale, QObject, QProcess, QUrl, Signal, Slot
from PySide6.QtGui import QIcon, QWindow
from PySide6.QtQml import QQmlApplicationEngine, qmlRegisterSingletonType
from PySide6.QtWidgets import QApplication, QMenu, QSystemTrayIcon

from notifications import Notice, Notifications
from runtime import HelperProcess, MediaPlayers

HERE = Path(__file__).resolve().parent
SHELL = HERE.parent / "quickshell"
CALL_APP = SHELL / "CallApp"
APP_ID = "dev.localworkbench.PhoneBridge"


def call_notice(call, armed):
    state = call.get("state")
    mode = "video" if call.get("videoState") == "video" else "voice"
    caps = set(call.get("capabilities", [])) if armed and not call.get("protected") else set()
    party = call.get("contactName") or call.get("number") or "Unknown caller"
    actions = [("default", "Open call")]
    if call.get("protected"):
        party = "Continue on your phone"
    if state in ("INCOMING", "WAITING", "RINGING") and call.get("direction") != "outgoing":
        title = f"Incoming {mode} call"
        choices = [("answer", "Answer"), ("reject", "Decline")]
    elif state in ("DIALING", "CONNECTING") or (state == "RINGING" and call.get("direction") == "outgoing"):
        title = f"Outgoing {mode} call"
        choices = [("hangup", "Cancel call")]
    elif "video.accept" in caps and "video.reject" in caps:
        title = "Switch to a video call?"
        choices = [("video.accept", "Switch to video"), ("video.reject", "Keep voice")]
    elif call.get("videoRequestedAt"):
        title = "Video request sent"
        choices = [("cancel-request", "Cancel request")]
    elif state == "VOICEMAIL":
        title = "Connected to voicemail"
        choices = [("hangup", "End call")]
    elif state == "HOLDING":
        title = "Call on hold"
        choices = [("resume", "Resume"), ("hangup", "End call")]
    elif state == "DISCONNECTING":
        title = "Ending call"
        choices = []
    else:
        title = f"{mode.capitalize()} call in progress"
        choices = [("hold", "Hold"), ("hangup", "End call")]
    actions.extend((key, label) for key, label in choices if key in caps)
    return Notice(title, party, tuple(actions), title)


def measure(value, units):
    value = max(0, value)
    unit = 0
    while value >= 1000 and unit < len(units) - 1:
        value /= 1000
        unit += 1
    digits = 1 if unit and value < 100 else 0
    return f"{QLocale().toString(float(value), 'f', digits)} {units[unit]}"


class Desktop(QObject):
    openRequested = Signal(str)
    notificationAction = Signal(str, str, str)

    def __init__(self):
        super().__init__()
        self.calls = {}
        self.phone_notices = {}
        self.transfer_phase = ""
        self.reminder = ""

    @Slot()
    def openBackups(self):
        QProcess.startDetached(sys.executable, ["-B", str(HERE / "device_backups.py")])

    @Slot()
    def openRemote(self):
        QProcess.startDetached(sys.executable, ["-B", str(HERE / "remote_control.py")])

    def watch_notifications(self, bus):
        self.notifications = Notifications(bus, APP_ID)
        self.notifications.invoked.connect(self.notificationAction)

    @Slot(QObject, result=bool)
    def exposed(self, window):
        return isinstance(window, QWindow) and window.isExposed() and window.visibility() != QWindow.Visibility.Minimized

    @Slot("QVariantList", bool, bool)
    def updateCalls(self, rows, connected, armed):
        current = {c["id"]: c for c in rows if c.get("id")} if connected else {}
        for call_id in self.calls.keys() - current.keys():
            key = ("call", call_id)
            if connected:
                previous = call_notice(self.calls[call_id], armed)
                self.notifications.put(key, Notice("Call ended", previous.body, (("default", "Open recents"),), "ended", 7000))
            else:
                self.notifications.remove(key)
        for call_id, call in current.items():
            self.notifications.put(("call", call_id), call_notice(call, armed))
        self.calls = current

    @Slot("QVariantMap")
    def updatePreview(self, call):
        key = ("preview", "")
        if call:
            self.notifications.put(key, call_notice(call, True))
        else:
            self.notifications.remove(key)

    @Slot("QVariantMap")
    def updateTransfer(self, transfer):
        key = ("transfer", "")
        phase = transfer.get("phase", "")
        previous, self.transfer_phase = self.transfer_phase, phase
        active = phase in ("Sending", "Receiving")
        complete = phase in ("Sent", "Received")
        outcomes = {"Cancelled": "Transfer cancelled", "Unavailable": "Transfer unavailable", "Failed": "Transfer failed"}
        if active and phase != previous:
            self.notifications.remove(key)  # A previous transfer's Cancel action expires with it.
        if not active and not ((complete or phase in outcomes) and previous and phase != previous):
            if phase != previous or not phase:
                self.notifications.remove(key)
            return
        count = transfer.get("fileCount", 0)
        files = "1 file" if count == 1 else f"{count} files" if count else "files"
        title = f"{phase} {files}" if active or complete else outcomes[phase]
        actions = [("default", "Open sharing")]
        if phase == "Sending" and transfer.get("canCancel"):
            actions.append(("cancel", "Cancel transfer"))
        body = [transfer.get("message")]
        progress = None
        if active or complete:
            done = max(0, transfer.get("transferredBytes", transfer.get("bytes", 0)))
            total = transfer.get("totalBytes", -1)
            units = ("B", "kB", "MB", "GB", "TB")
            size = measure(done, units)
            metrics = [transfer.get("method")]
            if active:
                progress = min(100, int(100 * done // total)) if total > 0 else -1
                if progress >= 0:
                    body.append(f"{progress}%")
                if total >= 0:
                    size += " / " + measure(total, units)
            metrics.append(size)
            if active:
                metrics.append(measure(transfer.get("bitsPerSecond", 0), ("bit/s", "kbit/s", "Mbit/s", "Gbit/s")))
            body.append(" · ".join(filter(None, metrics)))
        self.notifications.put(key, Notice(title, "\n".join(filter(None, body)), tuple(actions), phase,
                                           0 if active else 7000, progress))

    @Slot("QVariantList", bool)
    def updateNotices(self, entries, announce):
        # Snapshots seed the cache on subscribe and reconnect. Only new or edited
        # handset alerts should interrupt the desktop user.
        current = {row["id"]: (row.get("app", ""), row.get("title", ""), row.get("text", ""))
                   for row in entries if row.get("id")}
        for key in self.phone_notices.keys() - current.keys():
            self.notifications.remove(("phone", key))
        for key, fields in current.items():
            if announce and fields != self.phone_notices.get(key):
                app, title, text = fields
                body = " · ".join(filter(None, (app, text)))
                self.notifications.put(("phone", key), Notice(title or app or "Phone notification", body,
                                       (("default", "Open messages"),), fields, -1))
        self.phone_notices = current

    @Slot(str, str)
    def updateReminder(self, reminder_id, party):
        if self.reminder and self.reminder != reminder_id:
            self.notifications.remove(("reminder", self.reminder))
        self.reminder = reminder_id
        if reminder_id:
            self.notifications.put(("reminder", reminder_id), Notice("Call reminder", party,
                                   (("default", "Open reminder"),), "due", -1))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--background", action="store_true", help="Receive live notifications with the main window hidden")
    mode.add_argument("--sharing", action="store_true", help="Open the Sharing page")
    mode.add_argument("--remote", action="store_true", help="Open paired phone screens")
    args = parser.parse_args()
    if args.remote:
        os.execv(sys.executable, [sys.executable, "-B", str(HERE / "remote_control.py")])

    application = Gio.Application(application_id=APP_ID)
    # Register before loading the UI or subscribing to the daemon. A second
    # launcher invocation raises the existing window, including on tray-less desktops.
    desktop = Desktop()
    application.connect("activate", lambda _: desktop.openRequested.emit(""))
    for page in ("sharing", "messages", "remote"):
        action = Gio.SimpleAction.new(page, None)
        action.connect("activate", lambda action, _: desktop.openRequested.emit(action.get_name()))
        application.add_action(action)
    try:
        application.register(None)
    except GLib.Error as error:
        sys.exit(f"Could not register PhoneBridge in this desktop session: {error.message}")
    if application.get_is_remote():
        if args.sharing:
            application.activate_action("sharing", None)
        elif not args.background:
            application.activate()
        return 0

    app = QApplication([sys.argv[0]])
    app.setApplicationName("PhoneBridge")
    app.setOrganizationName("PhoneBridge")
    app.setDesktopFileName(APP_ID)
    app.setQuitOnLastWindowClosed(False)
    icon = QIcon(str(HERE / "phonebridge.svg"))
    app.setWindowIcon(icon)
    desktop.watch_notifications(application.get_dbus_connection())
    engine = QQmlApplicationEngine()
    # The companion widgets use this project's own theme module in both hosts.
    theme = QUrl.fromLocalFile(str(SHELL / "StatusbarApp/BarTheme/Theme.qml"))
    qmlRegisterSingletonType(theme, "qs.StatusbarApp.BarTheme", 1, 0, "Theme")
    bridge = HelperProcess(CALL_APP / "phonebridge_client.py", "widget", parent=app)
    ring = HelperProcess(CALL_APP / "ringtone_audio.py", parent=app)
    voicemail = HelperProcess(CALL_APP / "voicemail_media.py", parent=app)
    players = MediaPlayers(application.get_dbus_connection(), app)
    engine.setInitialProperties(dict(host=desktop, bridgeWorker=bridge, ringtoneWorker=ring,
                                     voicemailWorker=voicemail, media=players,
                                     stateHome=os.environ.get("XDG_STATE_HOME") or str(Path.home() / ".local/state")))
    engine.load(QUrl.fromLocalFile(str(HERE / "Main.qml")))
    if not engine.rootObjects():
        return 1

    tray = QSystemTrayIcon(icon, app)
    tray.setToolTip("PhoneBridge")
    menu = QMenu()
    menu.addAction("Open PhoneBridge", lambda: desktop.openRequested.emit(""))
    menu.addAction("Sharing", lambda: desktop.openRequested.emit("sharing"))
    menu.addAction("Remote control", desktop.openRemote)
    menu.addSeparator()
    menu.addAction("Quit PhoneBridge", app.quit)
    tray.setContextMenu(menu)
    tray.activated.connect(lambda reason: desktop.openRequested.emit("")
                           if reason == QSystemTrayIcon.ActivationReason.Trigger else None)
    tray.show()
    if not args.background:
        desktop.openRequested.emit("sharing" if args.sharing else "")
    try:
        return app.exec()
    finally:
        tray.hide()
        for worker in (bridge, ring, voicemail):
            worker.stop()
        desktop.notifications.stop()


if __name__ == "__main__":
    sys.exit(main())
