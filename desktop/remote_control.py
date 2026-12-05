"""Per-phone Qt windows for screen shares approved in PhoneBridge Companion."""
import json
import os
from pathlib import Path
import struct
import sys
import time

from PySide6.QtCore import QEvent, QRectF, QSize, Qt, QTimer
from PySide6.QtGui import QColor, QImage, QKeySequence, QPainter
from PySide6.QtNetwork import QLocalSocket
from PySide6.QtWidgets import (QApplication, QDialog, QHBoxLayout, QLabel, QListWidget, QListWidgetItem,
                               QMainWindow, QPushButton, QVBoxLayout, QWidget)


def socket_path():
    return str(Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")) / "phonebridge/screens.sock")


def write_command(socket, message):
    socket.write((json.dumps(message, ensure_ascii=False, separators=(",", ":")) + "\n").encode())


class ScreenView(QWidget):
    keys = {Qt.Key.Key_Left: 21, Qt.Key.Key_Right: 22, Qt.Key.Key_Up: 19, Qt.Key.Key_Down: 20,
            Qt.Key.Key_Return: 66, Qt.Key.Key_Enter: 66, Qt.Key.Key_Backspace: 67, Qt.Key.Key_Delete: 112,
            Qt.Key.Key_Tab: 61, Qt.Key.Key_Home: 122, Qt.Key.Key_End: 123, Qt.Key.Key_PageUp: 92, Qt.Key.Key_PageDown: 93}

    def __init__(self, send, parent=None):
        super().__init__(parent)
        self.send = send
        self.image = QImage()
        self.interactive = False
        self.paths = {}
        self.started = 0.0
        self.setMinimumSize(160, 120)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setAttribute(Qt.WidgetAttribute.WA_AcceptTouchEvents)
        self.setAttribute(Qt.WidgetAttribute.WA_InputMethodEnabled)

    def area(self):
        if self.image.isNull():
            return QRectF()
        size = self.image.size().scaled(self.size(), Qt.AspectRatioMode.KeepAspectRatio)
        return QRectF((self.width() - size.width()) / 2, (self.height() - size.height()) / 2, size.width(), size.height())

    def paintEvent(self, event):
        painter = QPainter(self)
        painter.fillRect(self.rect(), QColor(16, 17, 19))
        if not self.image.isNull():
            painter.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
            painter.drawImage(self.area(), self.image)

    def point(self, pos, clamp=False):
        area = self.area()
        if area.isEmpty() or not self.interactive or (not clamp and not area.contains(pos)):
            return None
        return [max(0, min(1, (pos.x() - area.left()) / area.width())),
                max(0, min(1, (pos.y() - area.top()) / area.height()))]

    def add_point(self, contact, pos):
        path = self.paths.get(contact)
        point = self.point(pos, clamp=path is not None)
        if point is None:
            return
        if path is None:
            if len(self.paths) < 5:
                self.paths[contact] = [point]
        elif path[-1] != point:
            if len(path) == 64:
                path[:] = path[::2]
            path.append(point)

    def finish(self):
        if self.paths and self.interactive:
            duration = round((time.monotonic() - self.started) * 1000)
            self.send("gesture", strokes=list(self.paths.values()), duration=max(35, min(3000, duration)))
        self.paths.clear()

    def mousePressEvent(self, event):
        if event.button() == Qt.MouseButton.LeftButton and self.point(event.position()) is not None:
            self.paths.clear()
            self.started = time.monotonic()
            self.add_point(0, event.position())
            self.setFocus()
        elif event.button() == Qt.MouseButton.RightButton and self.interactive:
            self.send("nav", action="back")

    def mouseMoveEvent(self, event):
        if 0 in self.paths:
            self.add_point(0, event.position())

    def mouseReleaseEvent(self, event):
        if event.button() == Qt.MouseButton.LeftButton and 0 in self.paths:
            self.add_point(0, event.position())
            self.finish()

    def wheelEvent(self, event):
        point = self.point(event.position())
        delta = event.angleDelta().y() or event.pixelDelta().y()
        if point and delta:
            step = .14 if delta > 0 else -.14
            x, y = point
            self.send("gesture", strokes=[[[x, max(0, min(1, y-step))], [x, max(0, min(1, y+step))]]], duration=180)

    def event(self, event):
        kind = event.type()
        if kind in (QEvent.Type.TouchBegin, QEvent.Type.TouchUpdate, QEvent.Type.TouchEnd):
            if kind == QEvent.Type.TouchBegin:
                self.started = time.monotonic()
                self.paths.clear()
                self.setFocus()
            for point in event.points():
                self.add_point(point.id(), point.position())
            if kind == QEvent.Type.TouchEnd:
                self.finish()
            event.accept()
            return True
        if kind == QEvent.Type.TouchCancel:
            self.paths.clear()
        if kind == QEvent.Type.KeyPress and event.key() == Qt.Key.Key_Tab and self.interactive:
            self.keyPressEvent(event)
            return True
        return super().event(event)

    def type_text(self, text):
        if self.interactive:
            # The phone limits each commit to 1024 UTF-16 code units.
            for i in range(0, min(len(text), 16384), 512):
                self.send("text", text=text[i:i+512])

    def inputMethodEvent(self, event):
        self.type_text(event.commitString())
        event.accept()

    def keyPressEvent(self, event):
        if not self.interactive:
            return
        key = event.key()
        if event.matches(QKeySequence.StandardKey.Paste):
            self.type_text(QApplication.clipboard().text())
        elif key == Qt.Key.Key_Escape:
            self.send("nav", action="back")
        else:
            mods = event.modifiers()
            meta = (1 if mods & Qt.KeyboardModifier.ShiftModifier else 0) | (4096 if mods & Qt.KeyboardModifier.ControlModifier else 0) | (2 if mods & Qt.KeyboardModifier.AltModifier else 0)
            if key in self.keys:
                self.send("key", code=self.keys[key], meta=meta)
            elif meta & (4096 | 2) and Qt.Key.Key_A <= key <= Qt.Key.Key_Z:
                self.send("key", code=29 + key - Qt.Key.Key_A, meta=meta)
            elif event.text() and event.text().isprintable():
                self.type_text(event.text())
        event.accept()


class PhoneWindow(QMainWindow):
    def __init__(self, session_id, name, path):
        super().__init__()
        self.setAttribute(Qt.WidgetAttribute.WA_DeleteOnClose)
        self.setWindowTitle(name + " · PhoneBridge")
        self.resize(440, 720)
        self.player = None
        self.info = {}
        self.session_id = session_id
        self.data = bytearray()
        self.ended = False
        self.screen = ScreenView(self.control)
        self.setCentralWidget(self.screen)
        self.toolbar = self.addToolBar("Phone navigation")
        self.toolbar.setMovable(False)
        self.navigation = []
        for label, action in (("Back", "back"), ("Home", "home"), ("Recents", "recents")):
            item = self.toolbar.addAction(label, lambda checked=False, action=action: self.control("nav", action=action))
            item.setEnabled(False)
            self.navigation.append(item)
        self.toolbar.addSeparator()
        self.toolbar.addAction("Stop sharing", self.close)
        self.statusBar().showMessage("Connecting to phone…")
        self.socket = QLocalSocket(self)
        self.socket.connected.connect(lambda: write_command(self.socket, {"op": "attach", "id": session_id}))
        self.socket.readyRead.connect(self.receive)
        self.socket.disconnected.connect(lambda: self.stop("Screen sharing ended"))
        self.socket.errorOccurred.connect(lambda _: self.stop("Phone session unavailable"))
        self.tick = QTimer(self)
        self.tick.timeout.connect(self.refresh)
        self.tick.start(12)
        self.socket.connectToServer(path)

    def control(self, op, **fields):
        if not self.ended and (op == "sync" or self.screen.interactive):
            write_command(self.socket, {"op": op, "epoch": self.info.get("epoch", 0), **fields})

    def receive(self):
        self.data.extend(bytes(self.socket.readAll()))
        try:
            while len(self.data) >= 4 and not self.ended:
                length = struct.unpack_from(">I", self.data)[0]
                if not 1 < length <= 2 * 1024 * 1024:
                    raise ValueError("Invalid screen packet")
                if len(self.data) < length + 4:
                    break
                kind = bytes(self.data[4:5])
                payload = bytes(self.data[5:4+length])
                del self.data[:4+length]
                if kind == b"J":
                    info = json.loads(payload)
                    if info.get("op") != "info" or any(type(info.get(k)) is not int or not 1 <= info[k] <= 4096 for k in ("width", "height")):
                        raise ValueError("Invalid screen dimensions")
                    size_changed = any(self.info.get(k) != info[k] for k in ("width", "height"))
                    self.info = info
                    self.enable_input(False)
                    if size_changed:
                        self.screen.image = QImage()
                        self.screen.update()
                        if self.player:
                            self.player.close()
                        from remote_media import ScreenPlayer
                        self.player = ScreenPlayer(lambda: self.control("sync"))
                    self.player.set_audio(bool(info.get("audio")))
                elif self.player and kind in (b"K", b"V", b"A"):
                    self.player.feed(kind, payload)
        except (ImportError, ValueError, RuntimeError) as error:
            self.stop(str(error))

    def enable_input(self, enabled):
        self.screen.interactive = enabled
        if not enabled:
            self.screen.paths.clear()
        for action in self.navigation:
            action.setEnabled(enabled)

    def refresh(self):
        if not self.player:
            return
        try:
            image = self.player.poll()
            if image is not None and image.size() == QSize(self.info["width"], self.info["height"]):
                self.screen.image = image
                self.screen.update()
                self.enable_input(self.info.get("input") is True)
                decoder = self.player.decoder
                acceleration = "Software" if decoder in ("avdec_h264", "openh264dec") else "Hardware"
                parts = ["Remote input" if self.screen.interactive else "View only", f"{acceleration} · {decoder}"]
                if self.player.audio_error:
                    parts.append(self.player.audio_error)
                elif self.info.get("audio"):
                    parts.append("Playback audio")
                self.statusBar().showMessage("   |   ".join(parts))
        except RuntimeError as error:
            self.stop(str(error))

    def stop(self, message):
        if self.ended:
            return
        self.ended = True
        self.tick.stop()
        self.socket.abort()
        self.data.clear()
        if self.player:
            self.player.close()
            self.player = None
        self.enable_input(False)
        self.screen.image = QImage()
        self.screen.update()
        self.statusBar().showMessage(message)

    def closeEvent(self, event):
        self.stop("Screen sharing ended")
        super().closeEvent(event)


class RemotePhones(QDialog):
    def __init__(self, path=None):
        super().__init__()
        self.path = path or socket_path()
        self.setWindowTitle("Remote control · PhoneBridge")
        self.resize(410, 310)
        self.windows = {}
        self.query = None
        layout = QVBoxLayout(self)
        self.notice = QLabel()
        self.notice.setWordWrap(True)
        layout.addWidget(self.notice)
        self.list = QListWidget()
        layout.addWidget(self.list)
        self.open_button = QPushButton("Open phone")
        self.open_button.setEnabled(False)
        self.open_button.clicked.connect(self.open_selected)
        buttons = QHBoxLayout()
        buttons.addStretch()
        buttons.addWidget(self.open_button)
        layout.addLayout(buttons)
        self.list.currentItemChanged.connect(lambda item, _: self.open_button.setEnabled(item is not None))
        self.list.itemDoubleClicked.connect(lambda *_: self.open_selected())
        self.timer = QTimer(self)
        self.timer.setInterval(1200)
        self.timer.timeout.connect(self.discover)

    def showEvent(self, event):
        super().showEvent(event)
        self.discover()
        self.timer.start()

    def hideEvent(self, event):
        self.timer.stop()
        super().hideEvent(event)

    def discover(self):
        if self.query is not None:
            return
        sock = QLocalSocket(self)
        self.query = sock
        sock.connected.connect(lambda: write_command(sock, {"op": "list"}))
        def done():
            if self.query is not sock:
                return
            self.query = None
            sock.deleteLater()
        def failed():
            if self.query is sock and not sock.property("received"):
                self.update_phones([], "Start the PhoneBridge desktop service to connect.")
            done()
        def receive():
            if sock.canReadLine():
                try:
                    phones = json.loads(bytes(sock.readLine()))["phones"]
                    sock.setProperty("received", True)
                    self.update_phones(phones, "")
                except (KeyError, ValueError):
                    failed()
        sock.readyRead.connect(receive)
        sock.disconnected.connect(done)
        sock.errorOccurred.connect(lambda _: failed())
        sock.connectToServer(self.path)

    def update_phones(self, phones, error):
        previous = self.list.currentItem()
        selected = previous.data(Qt.ItemDataRole.UserRole) if previous else ""
        self.list.clear()
        for phone in sorted(phones, key=lambda p: (p["name"], p["id"])):
            row = QListWidgetItem(phone["name"] + (" · Open" if phone["open"] else ""))
            row.setData(Qt.ItemDataRole.UserRole, phone["id"])
            row.setData(Qt.ItemDataRole.UserRole + 1, phone["name"])
            self.list.addItem(row)
            if phone["id"] == selected:
                self.list.setCurrentItem(row)
        if self.list.count() and self.list.currentRow() < 0:
            self.list.setCurrentRow(0)
        self.notice.setText(error or ("Choose a phone to open its screen." if phones else
            "On your paired phone, open PhoneBridge → Remote control → Share screen."))

    def open_selected(self):
        row = self.list.currentItem()
        if row is None:
            return
        key = row.data(Qt.ItemDataRole.UserRole)
        if key not in self.windows:
            window = PhoneWindow(key, row.data(Qt.ItemDataRole.UserRole + 1), self.path)
            self.windows[key] = window
            window.destroyed.connect(lambda *_: self.windows.pop(key, None))
        window = self.windows[key]
        window.showNormal()
        window.raise_()
        window.activateWindow()
        window.screen.setFocus()

    def shutdown(self):
        for window in list(self.windows.values()):
            window.close()
        self.close()


def main():
    from gi.repository import Gio
    from PySide6.QtGui import QIcon
    instance = Gio.Application(application_id="dev.localworkbench.PhoneBridge.Remote")
    instance.register(None)
    if instance.get_is_remote():
        instance.activate()
        return 0
    app = QApplication(sys.argv[:1])
    app.setApplicationName("PhoneBridge Remote Control")
    app.setDesktopFileName("dev.localworkbench.PhoneBridge.Remote")
    icon = Path(__file__).with_name("phonebridge.svg")
    app.setWindowIcon(QIcon(str(icon)) if icon.is_file() else QIcon.fromTheme("smartphone"))
    manager = RemotePhones()
    def show(*_):
        manager.showNormal()
        manager.raise_()
        manager.activateWindow()
    instance.connect("activate", show)
    show()
    try:
        return app.exec()
    finally:
        manager.shutdown()


if __name__ == "__main__":
    sys.exit(main())
