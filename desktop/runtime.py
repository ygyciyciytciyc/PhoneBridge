"""Qt adapters for the companion's existing newline-delimited workers and MPRIS players."""
import sys

from gi.repository import Gio, GLib
from PySide6.QtCore import QObject, QProcess, Property, Signal, Slot


class HelperProcess(QObject):
    lineRead = Signal(str)
    started = Signal()
    exited = Signal(int, int)
    runningChanged = Signal()

    def __init__(self, script, *arguments, parent=None):
        super().__init__(parent)
        self.process = QProcess(self)
        self.process.setProgram(sys.executable)
        self.process.setArguments(["-B", str(script), *arguments])
        self.process.setProcessChannelMode(QProcess.ProcessChannelMode.ForwardedErrorChannel)
        self.process.stateChanged.connect(self.runningChanged)
        self.process.started.connect(self.started)
        self.process.readyReadStandardOutput.connect(self.read_lines)
        self.process.finished.connect(self.finished)
        self.process.errorOccurred.connect(self.process_error)
        self.pending = bytearray()

    @Property(bool, notify=runningChanged)
    def running(self):
        return self.process.state() != QProcess.ProcessState.NotRunning

    @running.setter
    def running(self, enabled):
        if enabled and not self.running:
            self.pending.clear()
            self.process.start()
        elif not enabled and self.running:
            self.process.closeWriteChannel()

    @Slot(str)
    def write(self, text):
        if self.running:
            self.process.write(text.encode())

    def read_lines(self):
        self.pending.extend(bytes(self.process.readAllStandardOutput()))
        start = 0
        while (end := self.pending.find(b"\n", start)) != -1:
            self.lineRead.emit(self.pending[start:end].decode("utf-8", errors="replace"))
            start = end + 1
        del self.pending[:start]

    def finished(self, code, status):
        self.read_lines()
        self.exited.emit(code, status.value)

    def process_error(self, error):
        if error == QProcess.ProcessError.FailedToStart:
            self.exited.emit(-1, QProcess.ExitStatus.CrashExit.value)

    def stop(self):
        if self.running:
            self.process.closeWriteChannel()
            if not self.process.waitForFinished(800):
                self.process.kill()
                self.process.waitForFinished(800)


class MediaPlayers(QObject):
    """Only previews and the legacy ringtone fallback need UI-owned MPRIS controls."""
    root = "org.mpris.MediaPlayer2"
    player = root + ".Player"
    path = "/org/mpris/MediaPlayer2"

    def __init__(self, bus, parent=None):
        super().__init__(parent)
        self.bus = bus

    def properties(self, name, interface):
        return self.bus.call_sync(name, self.path, "org.freedesktop.DBus.Properties", "GetAll",
                                  GLib.Variant("(s)", (interface,)), None,
                                  Gio.DBusCallFlags.NO_AUTO_START, 500, None).unpack()[0]

    @Slot(result="QVariantList")
    def players(self):
        if self.bus is None:
            return []
        try:
            names, = self.bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus",
                                        "org.freedesktop.DBus", "ListNames", None, None,
                                        Gio.DBusCallFlags.NONE, 500, None).unpack()
        except GLib.Error:
            return []
        players = []
        for name in names:
            if not name.startswith(self.root + "."):
                continue
            try:
                status = self.properties(name, self.player)
                identity = self.properties(name, self.root)
            except GLib.Error:
                continue
            metadata = status.get("Metadata", {})
            players.append(dict(dbusName=name, identity=identity.get("Identity", ""),
                                desktopEntry=identity.get("DesktopEntry", ""), metadata=metadata,
                                trackTitle=metadata.get("xesam:title", ""),
                                paused=status.get("PlaybackStatus") == "Paused",
                                isPlaying=status.get("PlaybackStatus") == "Playing",
                                canPause=status.get("CanPause", False), canPlay=status.get("CanPlay", False)))
        return players

    @Slot("QVariantMap", result=bool)
    def isPaused(self, player):
        return player.get("paused", False)

    def control(self, name, command):
        if self.bus and name.startswith(self.root + "."):
            self.bus.call(name, self.path, self.player, command, None, None,
                          Gio.DBusCallFlags.NO_AUTO_START, 1000, None, None)

    @Slot(str)
    def pause(self, name):
        self.control(name, "Pause")

    @Slot(str)
    def play(self, name):
        self.control(name, "Play")
