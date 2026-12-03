"""Deliver live activity through the session's freedesktop notification service."""
from dataclasses import dataclass
import os

import gi
gi.require_version("Notify", "0.7")
from gi.repository import Gio, GLib, Notify
from PySide6.QtCore import QObject, Qt, QTimer, Signal
from PySide6.QtWidgets import (QDialog, QGroupBox, QHBoxLayout, QLabel, QProgressBar,
                               QPushButton, QScrollArea, QVBoxLayout, QWidget)


@dataclass(frozen=True)
class Notice:
    title: str
    body: str
    actions: tuple[tuple[str, str], ...]
    phase: str | tuple[str, str, str]
    timeout: int = 0
    progress: int | None = None  # -1 is an active transfer with an unknown size.


class NotificationWindow(QDialog):
    """System-styled, non-modal fallback for sessions without a notification server."""
    def __init__(self, invoke, dismiss):
        super().__init__()
        self.invoke = invoke
        self.dismiss = dismiss
        self.rows = {}
        self.setWindowTitle("PhoneBridge notifications")
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating)
        self.resize(420, 230)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        contents = QWidget()
        self.list = QVBoxLayout(contents)
        self.list.setAlignment(Qt.AlignmentFlag.AlignTop)
        scroll.setWidget(contents)
        QVBoxLayout(self).addWidget(scroll)
        self.rejected.connect(self.dismiss_visible)

    def put(self, key, data):
        if key not in self.rows:
            group = QGroupBox()
            body = QLabel()
            body.setTextFormat(Qt.TextFormat.PlainText)
            body.setWordWrap(True)
            bar = QProgressBar()
            buttons = QHBoxLayout()
            layout = QVBoxLayout(group)
            layout.addWidget(body)
            layout.addWidget(bar)
            layout.addLayout(buttons)
            self.list.insertWidget(0, group)
            self.rows[key] = (group, body, bar, buttons, None)
        group, body, bar, buttons, previous = self.rows[key]
        group.setTitle(data.title.replace("&", "&&"))
        body.setText(data.body)
        bar.setVisible(data.progress is not None)
        if data.progress is not None:
            bar.setRange(0, 0 if data.progress < 0 else 100)
            bar.setValue(max(0, data.progress))
        if previous != data.actions:
            while buttons.count():
                widget = buttons.takeAt(0).widget()
                widget.hide()
                widget.deleteLater()
            for action, label in data.actions:
                button = QPushButton(label)
                button.clicked.connect(lambda _, a=action: self.invoke(key, a))
                buttons.addWidget(button)
            close = QPushButton("Dismiss")
            close.clicked.connect(lambda: self.dismiss(key))
            buttons.addWidget(close)
            self.rows[key] = (group, body, bar, buttons, data.actions)
        if not self.isVisible():
            self.show()

    def remove(self, key):
        row = self.rows.pop(key, None)
        if row:
            row[0].hide()
            self.list.removeWidget(row[0])
            row[0].deleteLater()
        if not self.rows:
            self.hide()

    def dismiss_visible(self):
        for key in list(self.rows):
            self.dismiss(key)


class Notifications(QObject):
    invoked = Signal(str, str, str)

    def __init__(self, bus, app_id):
        super().__init__()
        self.app_id = app_id
        self.items = {}
        self.native = {}
        self.dismissed = set()
        self.timers = {}
        self.window = None
        self.owner = None  # Wait for the initial name lookup before choosing a surface.
        self.capabilities = set()
        Notify.init("PhoneBridge")
        self.watch = 0
        if bus is None:
            self.set_owner("")
        else:
            self.watch = Gio.bus_watch_name_on_connection(
                bus, "org.freedesktop.Notifications", Gio.BusNameWatcherFlags.AUTO_START,
                lambda connection, name, owner: self.set_owner(owner), lambda *_: self.set_owner(""))

    def set_owner(self, owner):
        if self.owner == owner:
            return
        self.owner = owner
        self.native.clear()  # Notification IDs belong to one server instance.
        try:
            self.capabilities = set(Notify.get_server_caps() or ()) if owner else set()
        except GLib.Error:
            self.capabilities = set()
        for key in self.items.keys() - self.dismissed:
            self.show(key)

    def put(self, key, data):
        previous = self.items.get(key)
        if previous == data:
            return
        self.items[key] = data
        if previous is None or previous.phase != data.phase:
            self.dismissed.discard(key)
        timer = self.timers.pop(key, None)
        if timer:
            timer.stop()
            timer.deleteLater()
        if data.timeout > 0:
            timer = self.timers[key] = QTimer(self)
            timer.setSingleShot(True)
            timer.timeout.connect(lambda: self.remove(key))
            timer.start(data.timeout)
        if key not in self.dismissed:
            self.show(key)

    def show(self, key):
        if self.owner is None:
            return
        data = self.items[key]
        if self.owner:
            notice = self.native.get(key)
            new = notice is None
            if new:
                notice = self.native[key] = Notify.Notification.new(data.title, None, self.app_id)
                notice.connect("closed", lambda obj: self.closed(key, obj))
                notice.set_hint("desktop-entry", GLib.Variant("s", self.app_id))
            title, body = data.title, data.body
            if "body" not in self.capabilities:
                title, body = " · ".join([title, *body.splitlines()]), ""
            elif "body-markup" in self.capabilities:
                body = GLib.markup_escape_text(body)
            notice.update(title, body, self.app_id)
            notice.clear_actions()
            if "actions" in self.capabilities:
                for action, label in data.actions:
                    notice.add_action(action, label, lambda obj, name, *_: self.activate(key, name, obj), None)
            value = data.progress
            notice.set_hint("value", GLib.Variant("i", value) if value is not None and value >= 0 else None)
            notice.set_hint("resident", GLib.Variant("b", data.timeout == 0))
            # Call audio already comes from PhoneBridge. Progress updates are silent, too.
            if key[0] in ("call", "preview", "transfer"):
                notice.set_hint("suppress-sound", GLib.Variant("b", True))
            notice.set_timeout(data.timeout)
            try:
                notice.show()
            except GLib.Error:
                # The desktop can decline a banner. Only loss of the service
                # itself should switch delivery to our fallback window.
                if new:
                    self.native.pop(key, None)
            if self.window:
                self.window.remove(key)
            return
        if self.window is None:
            self.window = NotificationWindow(self.activate, self.dismiss)
        self.window.put(key, data)

    def activate(self, key, action, native=None):
        data = self.items.get(key)
        if (not data or key in self.dismissed or action not in dict(data.actions)
                or (native is not None and self.native.get(key) is not native)):
            return
        # Qt's Wayland shell consumes this single-use token in requestActivate().
        token = native.get_activation_token() if native and action == "default" else None
        if token:
            os.environ["XDG_ACTIVATION_TOKEN"] = token
        try:
            self.invoked.emit(*key, action)
        finally:
            if token:
                os.environ.pop("XDG_ACTIVATION_TOKEN", None)

    def closed(self, key, notice):
        if self.native.get(key) is notice:
            self.native.pop(key)
            self.dismissed.add(key)

    def dismiss(self, key):
        self.dismissed.add(key)
        self.hide(key)

    def hide(self, key):
        obj = self.native.pop(key, None)
        if obj:
            try:
                obj.close()
            except GLib.Error:
                pass
        if self.window:
            self.window.remove(key)

    def remove(self, key):
        self.items.pop(key, None)
        self.dismissed.discard(key)
        timer = self.timers.pop(key, None)
        if timer:
            timer.stop()
            timer.deleteLater()
        self.hide(key)

    def stop(self):
        if self.watch:
            Gio.bus_unwatch_name(self.watch)
        for key in list(self.items):
            self.remove(key)
        Notify.uninit()
