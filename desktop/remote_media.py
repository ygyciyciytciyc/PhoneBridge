"""Low-latency native playback for a single Android screen window."""
import gi

gi.require_version("Gst", "1.0")
gi.require_version("GstVideo", "1.0")
from gi.repository import Gst, GstVideo
from PySide6.QtGui import QImage

Gst.init(None)

# GStreamer's device-specific VA factories may have a render-node suffix.
def decoders():
    factories = Gst.ElementFactory.list_get_elements(Gst.ELEMENT_FACTORY_TYPE_DECODER, Gst.Rank.NONE)
    va = sorted(f.get_name() for f in factories if f.get_name().startswith("va") and f.get_name().endswith("h264dec"))
    names = [*va, "nvh264dec", "v4l2slh264dec", "v4l2h264dec", "avdec_h264", "openh264dec"]
    return [name for name in dict.fromkeys(names) if Gst.ElementFactory.find(name)]


def push(source, data):
    buffer = Gst.Buffer.new_allocate(None, len(data), None)
    buffer.fill(0, data)
    return source.emit("push-buffer", buffer) == Gst.FlowReturn.OK


class ScreenPlayer:
    def __init__(self, sync, audio_sink="autoaudiosink"):
        self.sync = sync
        self.audio_sink = audio_sink
        self.video = self.audio = None
        self.audio_error = ""
        self.decoder = ""
        self.candidates = iter(decoders())
        self.needs_key = True
        self.play_video()

    def play_video(self):
        if self.video:
            self.video.set_state(Gst.State.NULL)
            self.video = None
        for name in self.candidates:
            pipeline = None
            try:
                pipeline = Gst.parse_launch(
                    "appsrc name=source is-live=true format=time do-timestamp=true "
                    "caps=video/x-h264,stream-format=byte-stream,alignment=au ! h264parse ! "
                    + name + " name=decoder ! videoconvert ! video/x-raw,format=RGB ! "
                    "appsink name=frames drop=true max-buffers=1 sync=false enable-last-sample=false")
                element = pipeline.get_by_name("decoder")
                if element.find_property("max-display-delay"):
                    element.set_property("max-display-delay", 0)
                if name == "avdec_h264":
                    element.set_property("max-threads", 2)
                if pipeline.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
                    raise RuntimeError("Decoder unavailable")
            except Exception:
                if pipeline:
                    pipeline.set_state(Gst.State.NULL)
                continue
            self.video = pipeline
            self.decoder = name
            self.frames = pipeline.get_by_name("frames")
            self.source = pipeline.get_by_name("source")
            self.needs_key = True
            return
        raise RuntimeError("No working H.264 decoder. Install the GStreamer H.264 plugins.")

    def set_audio(self, enabled):
        if not enabled or self.audio or self.audio_error:
            if not enabled and self.audio:
                self.audio.set_state(Gst.State.NULL)
                self.audio = None
            return
        try:
            self.audio = Gst.parse_launch(
                "appsrc name=pcm is-live=true format=time do-timestamp=true "
                "caps=audio/x-raw,format=S16LE,rate=48000,channels=2,layout=interleaved ! "
                "queue leaky=downstream max-size-buffers=4 max-size-time=0 max-size-bytes=0 ! "
                "audioconvert ! audioresample ! " + self.audio_sink + " sync=false")
            self.pcm = self.audio.get_by_name("pcm")
            if self.audio.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
                raise RuntimeError("Audio output unavailable")
        except Exception:
            self.stop_audio()

    def stop_audio(self):
        if self.audio:
            self.audio.set_state(Gst.State.NULL)
            self.audio = None
        self.audio_error = "Desktop audio output unavailable"

    def feed(self, kind, data):
        if kind == b"A":
            if self.audio and self.pcm.get_property("current-level-bytes") < 32_000:
                push(self.pcm, data)
            return
        if self.source.get_property("current-level-bytes") > 384 * 1024:
            if not self.needs_key:
                self.sync()
            self.needs_key = True
            return
        if kind == b"K":
            self.needs_key = False
        if not self.needs_key and not push(self.source, data):
            self.needs_key = True
            self.sync()

    def poll(self):
        if self.audio and self.audio.get_bus().pop_filtered(Gst.MessageType.ERROR):
            self.stop_audio()
        if self.video.get_bus().pop_filtered(Gst.MessageType.ERROR):
            self.play_video()
            self.sync()
        sample = self.frames.emit("try-pull-sample", 0)
        if sample is None:
            return None
        info = GstVideo.VideoInfo.new_from_caps(sample.get_caps())
        buf = sample.get_buffer()
        ok, mapped = buf.map(Gst.MapFlags.READ)
        if not ok:
            return None
        try:
            return QImage(mapped.data, info.width, info.height, info.stride[0], QImage.Format.Format_RGB888).copy()
        finally:
            buf.unmap(mapped)

    def close(self):
        for pipeline in (self.video, self.audio):
            if pipeline:
                pipeline.set_state(Gst.State.NULL)
        self.video = self.audio = None
