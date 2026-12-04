"""PhoneBridge Webcam, the standalone Wi-Fi Direct receiver."""

import sys
import threading
from PySide6.QtCore import Qt, QThread, Signal, QTimer
from PySide6.QtGui import QIcon
from PySide6.QtWidgets import QApplication, QFormLayout, QLabel, QLineEdit, QPushButton, QVBoxLayout, QWidget

from direct import Invitation
from receiver import run


class Session(QThread):
    status = Signal(str)
    levels = Signal(str)
    error = Signal(str)

    def __init__(self, invite, parent):
        super().__init__(parent)
        self.invite = invite
        self.stop = threading.Event()

    def run(self):
        def metrics(r):
            values = []
            if "video" in r.tracks:
                values.append(f"{r.codec} · {r.video_size or 'Waiting for video'} · {r.video_frames} frames")
            if "audio" in r.tracks:
                values.append(f"Microphone · {r.audio_buffers} audio buffers")
            self.levels.emit("\n".join(values))

        try:
            run(self.invite, self.stop, self.status.emit, metrics)
        except Exception as e:
            if not self.stop.is_set():
                self.error.emit(str(e) or "The direct connection ended.")


class Window(QWidget):
    def __init__(self):
        super().__init__()
        self.worker = None
        self.closing = False
        self.setWindowTitle("PhoneBridge Webcam")
        self.setWindowIcon(QIcon.fromTheme("camera-web"))
        self.resize(500, 400)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(28, 26, 28, 26)
        layout.setSpacing(14)
        title = QLabel("Wireless webcam")
        font = title.font()
        font.setPointSize(22)
        font.setBold(True)
        title.setFont(font)
        layout.addWidget(title)
        hint = QLabel("Start a session on your phone, then enter its code or paste its connection details.")
        hint.setWordWrap(True)
        layout.addWidget(hint)
        form = QFormLayout()
        layout.addLayout(form)
        self.code = QLineEdit()
        self.code.setMaxLength(1600)
        self.code.setEchoMode(QLineEdit.EchoMode.PasswordEchoOnEdit)
        self.code.setPlaceholderText("Session code or connection details")
        form.addRow("Phone session", self.code)
        self.address = QLineEdit("192.168.49.1")
        self.address.setMaxLength(15)
        form.addRow("Wi-Fi Direct phone address", self.address)
        self.status = QLabel("Ready")
        self.status.setWordWrap(True)
        self.status.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        layout.addWidget(self.status)
        self.detail = QLabel()
        self.detail.setWordWrap(True)
        layout.addWidget(self.detail)
        layout.addStretch()
        note = QLabel(
            "The PC can use its Wi-Fi adapter for this session. Disconnecting restores its previous Wi-Fi connection."
        )
        note.setWordWrap(True)
        layout.addWidget(note)
        self.button = QPushButton("Connect over Wi-Fi Direct")
        self.button.setMinimumHeight(40)
        layout.addWidget(self.button)
        self.button.clicked.connect(self.action)
        self.code.returnPressed.connect(self.action)

    def action(self):
        if self.worker:
            self.worker.stop.set()
            self.status.setText("Disconnecting")
            self.button.setEnabled(False)
            return
        try:
            invite = Invitation.parse(self.code.text(), self.address.text())
        except ValueError as e:
            self.status.setText(str(e))
            return
        self.code.clear()
        self.code.setEnabled(False)
        self.address.setEnabled(False)
        self.detail.clear()
        self.status.setText("Connecting")
        self.button.setText("Disconnect")
        worker = Session(invite, self)
        self.worker = worker
        worker.status.connect(self.status.setText)
        worker.levels.connect(self.detail.setText)
        worker.error.connect(self.status.setText)

        def done():
            if worker.stop.is_set():
                self.status.setText("Stopped")
            self.worker = None
            self.button.setEnabled(True)
            self.button.setText("Connect over Wi-Fi Direct")
            self.address.setEnabled(True)
            self.code.setEnabled(True)
            self.detail.clear()
            worker.deleteLater()
            if self.closing:
                QTimer.singleShot(0, self.close)

        worker.finished.connect(done)
        worker.start()

    def closeEvent(self, event):
        if self.worker:
            self.closing = True
            self.worker.stop.set()
            event.ignore()
            self.status.setText("Restoring Wi-Fi")
        else:
            event.accept()


if __name__ == "__main__":
    app = QApplication(sys.argv)
    app.setApplicationName("PhoneBridge Webcam")
    app.setDesktopFileName("dev.localworkbench.PhoneBridge.Webcam")
    w = Window()
    w.show()
    sys.exit(app.exec())
