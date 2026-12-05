"""Render synthetic hardware/software decoded frames and exercise Qt input coordinate mapping."""
import json
import os
import struct
import tempfile
from pathlib import Path
import sys
import time

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "desktop"))
from PySide6.QtCore import QPoint, Qt
from PySide6.QtNetwork import QLocalServer
from PySide6.QtTest import QTest
from PySide6.QtWidgets import QApplication
from remote_control import PhoneWindow, ScreenView
from remote_media import Gst, ScreenPlayer


def two_windows(app, frames):
    def wait(predicate):
        for _ in range(300):
            app.processEvents()
            if predicate():
                return
            QTest.qWait(10)
        raise AssertionError("Window did not receive its own stream")

    def packet(data):
        return struct.pack(">I", len(data)) + data

    with tempfile.TemporaryDirectory() as folder:
        server = QLocalServer()
        path = str(Path(folder) / "screens.sock")
        assert server.listen(path)
        windows, sockets = [], []
        try:
            for number, encoded in enumerate(frames):
                window = PhoneWindow(str(number), f"Test phone {number}", path)
                windows.append(window)
                window.show()
                wait(server.hasPendingConnections)
                peer = server.nextPendingConnection()
                sockets.append(peer)
                wait(peer.canReadLine)
                assert json.loads(bytes(peer.readLine()))["id"] == str(number)
                meta = dict(op="info", width=320, height=192, epoch=number+1, input=True, audio=False)
                peer.write(packet(b"J" + json.dumps(meta).encode()) + packet(b"K" + encoded) * 3)
            wait(lambda: all(w.screen.interactive for w in windows))
            red, green = [w.screen.image.pixelColor(160, 96) for w in windows]
            assert red.red() > 220 and red.green() < 35 and green.green() > 220 and green.red() < 35
            QTest.mouseClick(windows[1].screen, Qt.MouseButton.LeftButton, pos=windows[1].screen.rect().center())
            wait(sockets[1].canReadLine)
            event = json.loads(bytes(sockets[1].readLine()))
            assert event["op"] == "gesture" and event["epoch"] == 2 and not sockets[0].canReadLine()
            sockets[0].abort()
            wait(lambda: windows[0].ended)
            assert windows[0].screen.image.isNull() and windows[1].screen.interactive
        finally:
            for window in windows:
                window.close()
            server.close()


def main():
    app = QApplication([])
    encoder = next((name for name in ("x264enc", "openh264enc") if Gst.ElementFactory.find(name)), None)
    assert encoder, "Install a GStreamer H.264 encoder for the synthetic fixture"
    options = " tune=zerolatency key-int-max=1" if encoder == "x264enc" else " gop-size=1"
    pipeline = Gst.parse_launch("videotestsrc name=pattern num-buffers=3 pattern=red ! video/x-raw,format=I420,width=320,height=192,framerate=30/1 ! " +
                                encoder + options + " ! h264parse config-interval=-1 ! video/x-h264,stream-format=byte-stream,alignment=au ! appsink name=out sync=false")
    player = ScreenPlayer(lambda: None, audio_sink="fakesink")
    try:
        pipeline.set_state(Gst.State.PLAYING)
        encoded = pipeline.get_by_name("out").emit("try-pull-sample", 3 * Gst.SECOND)
        assert encoded
        buf = encoded.get_buffer()
        data = buf.extract_dup(0, buf.get_size())
        image = None
        for _ in range(100):
            player.feed(b"K", data)
            time.sleep(.012)
            image = player.poll()
            if image is not None:
                break
        assert image and image.width() == 320 and image.height() == 192
        color = image.pixelColor(160, 96)
        assert color.red() > 220 and color.blue() < 35
        player.set_audio(True)
        player.feed(b"A", bytes(3840))
        assert not player.audio_error
        calls = []
        screen = ScreenView(lambda op, **fields: calls.append((op, fields)))
        screen.resize(640, 640)
        screen.image = image
        screen.interactive = True
        screen.show()
        app.processEvents()
        QTest.mouseClick(screen, Qt.MouseButton.LeftButton, pos=QPoint(250, 25))
        assert not calls, "Letterbox forwarded a tap"
        QTest.mouseClick(screen, Qt.MouseButton.LeftButton, pos=QPoint(320, 320))
        assert calls[0][0] == "gesture" and calls[0][1]["strokes"] == [[[.5, .5]]]
        QTest.keyClicks(screen, "Ab")
        assert [x[1]["text"] for x in calls[1:]] == ["A", "b"]
        screen.interactive = False
        QTest.keyClicks(screen, "no")
        assert len(calls) == 3
        pipeline.set_state(Gst.State.NULL)
        pipeline.get_by_name("pattern").set_property("pattern", "green")
        pipeline.set_state(Gst.State.PLAYING)
        green = pipeline.get_by_name("out").emit("try-pull-sample", 3 * Gst.SECOND).get_buffer()
        two_windows(app, [data, green.extract_dup(0, green.get_size())])
        print(f"Native Qt window rendered a 320x192 red test frame with {player.decoder}. Audio, input mapping and view-only mode passed.")
    finally:
        pipeline.set_state(Gst.State.NULL)
        player.close()


if __name__ == "__main__":
    main()
