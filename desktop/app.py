#!/usr/bin/env python3
"""Run the PhoneBridge companion as a regular Linux desktop application."""
import argparse
import hashlib
import os
from pathlib import Path
import sys

import gi
gi.require_version("Notify", "0.7")
from gi.repository import Gio, GLib, Notify
from PySide6.QtCore import QObject, Property, QUrl, Signal, Slot
from PySide6.QtGui import QIcon, QWindow
from PySide6.QtQml import QQmlApplicationEngine, qmlRegisterSingletonType
from PySide6.QtWidgets import QApplication, QMenu, QSystemTrayIcon

from runtime import HelperProcess, MediaPlayers

HERE = Path(__file__).resolve().parent
SHELL = HERE.parent / "quickshell"
CALL_APP = SHELL / "CallApp"
APP_ID = "dev.localworkbench.PhoneBridge"


class Desktop(QObject):
    openRequested = Signal(str)
    transferSupportChanged = Signal()
    transferDismissed = Signal()
    cancelTransfer = Signal()

    def __init__(self, application, parent=None):
        super().__init__(parent)
        self.application = application
        self.notices = {}
        self.published = set()
        self.transfer = None
        self.transfer_supported = False

    def watch_notifications(self):
        Notify.init("PhoneBridge")
        bus = self.application.get_dbus_connection()
        if bus:
            Gio.bus_watch_name_on_connection(bus, "org.freedesktop.Notifications", Gio.BusNameWatcherFlags.NONE,
                                             lambda *_: self.set_transfer_support(True),
                                             lambda *_: self.set_transfer_support(False))

    def set_transfer_support(self, supported):
        if self.transfer_supported != supported:
            self.transfer_supported = supported
            self.transfer = None
            self.transferSupportChanged.emit()

    @Property(bool, notify=transferSupportChanged)
    def nativeTransfers(self):
        return self.transfer_supported

    @Slot(str, str, int, bool, bool)
    def updateTransfer(self, title, body, percent, active, can_cancel):
        if not title:
            previous, self.transfer = self.transfer, None
            if previous:
                try:
                    previous.close()
                except GLib.Error:
                    pass
            return
        if not self.transfer_supported:
            return
        if self.transfer is None:
            self.transfer = Notify.Notification.new(title, None, APP_ID)
            self.transfer.connect("closed", self.transfer_closed)
            self.transfer.set_hint("desktop-entry", GLib.Variant("s", APP_ID))
            self.transfer.set_hint("suppress-sound", GLib.Variant("b", True))
        # Reusing the notification replaces its contents in place on the desktop.
        self.transfer.clear_actions()
        self.transfer.add_action("default", "Open sharing", lambda *_: self.openRequested.emit("sharing"), None)
        if can_cancel:
            self.transfer.add_action("cancel", "Cancel transfer", lambda *_: self.cancelTransfer.emit(), None)
        self.transfer.update(title, GLib.markup_escape_text(body), APP_ID)
        self.transfer.set_hint("value", GLib.Variant("i", percent) if active and percent >= 0 else None)
        self.transfer.set_timeout(0 if active else 7000)
        try:
            self.transfer.show()
        except GLib.Error:
            self.set_transfer_support(False)

    def transfer_closed(self, notice):
        if notice is self.transfer:
            self.transfer = None
            if notice.get_closed_reason() == 2:
                self.transferDismissed.emit()

    @Slot(QObject, result=bool)
    def exposed(self, window):
        return isinstance(window, QWindow) and window.isExposed() and window.visibility() != QWindow.Visibility.Minimized

    @Slot("QVariantList", bool)
    def updateNotices(self, entries, announce):
        # Snapshots seed the cache on subscribe/reconnect. Only a new or edited
        # handset notice should interrupt the desktop user.
        current = {row["id"]: (row.get("app", ""), row.get("title", ""), row.get("text", ""))
                   for row in entries if row.get("id")}
        for key in self.published - current.keys():
            self.application.withdraw_notification(self.notice_id(key))
            self.published.remove(key)
        for key, fields in current.items():
            if not announce or fields == self.notices.get(key):
                continue
            app, title, text = fields
            notice = Gio.Notification.new(title or app or "Phone notification")
            notice.set_body(" · ".join(filter(None, (app, text))))
            notice.set_default_action("app.messages")
            self.application.send_notification(self.notice_id(key), notice)
            self.published.add(key)
        self.notices = current

    @staticmethod
    def notice_id(key):
        return "phone-" + hashlib.sha256(key.encode()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--background", action="store_true", help="Listen for calls and transfers with the main window hidden")
    mode.add_argument("--sharing", action="store_true", help="Open the Sharing page")
    args = parser.parse_args()

    application = Gio.Application(application_id=APP_ID)
    # Register before loading the UI or subscribing to the daemon. A second
    # launcher invocation raises the existing window, including on tray-less desktops.
    desktop = Desktop(application)
    application.connect("activate", lambda _: desktop.openRequested.emit(""))
    for page in ("sharing", "messages"):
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
    desktop.watch_notifications()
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
        desktop.updateTransfer("", "", -1, False, False)
        desktop.updateNotices([], False)
        for worker in (bridge, ring, voicemail):
            worker.stop()


if __name__ == "__main__":
    sys.exit(main())
