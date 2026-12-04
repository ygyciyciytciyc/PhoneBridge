"""Receive send-only WebRTC RTP tracks and publish native Linux capture devices."""

import contextlib
import ctypes
import ctypes.util
import fcntl
import os
from pathlib import Path
import re
import threading
import time

import gi

gi.require_version("Gst", "1.0")
gi.require_version("GstSdp", "1.0")
gi.require_version("GstWebRTC", "1.0")
from gi.repository import Gst, GstSdp, GstWebRTC

from direct import authenticated, network, read, send

Gst.init(None)
MIC = "phonebridge_webcam_microphone"
VIDEO = {
    "H264": ("rtph264depay", "h264parse", "avdec_h264"),
    "H265": ("rtph265depay", "h265parse", "avdec_h265"),
    "AV1": ("rtpav1depay", "av1parse", "av1dec"),
}


def bind_ice(element, address):
    # webrtcbin owns a floating GstWebRTCICE. A PyGObject property wrapper can sink
    # that reference. Use the public GObject property and action with a counted reference.
    obj = ctypes.CDLL(ctypes.util.find_library("gobject-2.0"))
    ptr, string = ctypes.c_void_p, ctypes.c_char_p
    obj.g_object_get.argtypes = [ptr, string]
    obj.g_object_set.argtypes = [ptr, string]
    obj.g_signal_emit_by_name.argtypes = [ptr, string]
    obj.g_object_unref.argtypes = [ptr]
    ice = ptr()
    obj.g_object_get(hash(element), b"ice-agent", ctypes.byref(ice), ptr())
    if not ice:
        raise RuntimeError("No WebRTC ICE backend.")
    try:
        ok = ctypes.c_int()
        obj.g_object_set(ice, b"ice-tcp", ctypes.c_int(0), ptr())
        obj.g_signal_emit_by_name(ice, b"add-local-ip-address", string(address.encode()), ctypes.byref(ok))
        if not ok.value:
            raise RuntimeError("ICE could not bind to Wi-Fi Direct.")
    finally:
        obj.g_object_unref(ice)


def camera_path():
    for name in sorted(Path("/sys/class/video4linux").glob("video*/name")):
        if name.read_text().strip() == "PhoneBridge Webcam" and re.fullmatch(
            r"video[0-9]+", name.parent.name
        ):
            if "/virtual/video4linux/" in str(name.resolve()):
                device = Path("/dev") / name.parent.name
                if device.is_char_device() and os.access(device, os.W_OK | os.R_OK):
                    return str(device)
    raise RuntimeError("Load a writable v4l2loopback device named PhoneBridge Webcam with exclusive_caps=1.")


def candidates(sdp, address):
    lines = [s for s in sdp.splitlines() if s.startswith("a=candidate:")]

    def direct(line):
        parts = line.split()
        return (
            len(parts) >= 8
            and parts[1] == "1"
            and parts[2].lower() == "udp"
            and parts[4] == address
            and parts[6:8] == ["typ", "host"]
        )

    if not lines or not all(map(direct, lines)):
        raise ValueError("WebRTC needs UDP candidates on the direct interface.")


def checked_offer(msg, address):
    sdp, codec = msg["offer"], msg["codec"]
    if not isinstance(sdp, str) or not 100 < len(sdp) <= 96000 or "\0" in sdp or codec not in VIDEO:
        raise ValueError("Unsupported phone offer.")
    media = re.findall(r"^m=(\w+) ", sdp, re.M)
    expected = (["video"] if msg.get("video") is True else []) + (
        ["audio"] if msg.get("audio") is True else []
    )
    if (
        media != expected
        or not media
        or not re.search(r"^a=fingerprint:sha-256 (?:[0-9A-F]{2}:){31}[0-9A-F]{2}\s*$", sdp, re.I | re.M)
    ):
        raise ValueError("The phone offered unexpected media tracks.")
    for track in re.split(r"(?m)^m=", sdp)[1:]:
        if "a=sendonly" not in track.splitlines() or not re.search(
            r"(?i) UDP/TLS/RTP/SAVPF ", track.splitlines()[0]
        ):
            raise ValueError("Expected encrypted, send-only media.")
    candidates(sdp, address)
    return expected


def rtc_promise(element, action, *args):
    finished = threading.Event()
    promise = Gst.Promise.new_with_change_func(lambda *unused: finished.set(), None)
    element.emit(action, *args, promise)
    if not finished.wait(8):
        promise.interrupt()
        raise TimeoutError("WebRTC negotiation timed out.")
    reply = promise.get_reply()
    if reply and reply.has_field("error"):
        raise RuntimeError("WebRTC rejected the session description.")
    return reply.copy() if reply else None


class Receiver:
    def __init__(self, local, msg, remote):
        self.tracks = checked_offer(msg, remote)
        self.codec = msg["codec"]
        self.fps = msg.get("fps")
        if self.fps not in (15, 24, 30, 60):
            raise ValueError("Unsupported frame rate.")
        self.size = msg.get("width"), msg.get("height")
        if "video" in self.tracks and self.size not in (
            (320, 240),
            (640, 480),
            (1280, 720),
            (1920, 1080),
            (3840, 2160),
        ):
            raise ValueError("Unsupported camera resolution.")
        self.camera = camera_path() if "video" in self.tracks else None
        needs = {"webrtcbin", "nicesrc", "dtlssrtpdec"}
        if self.camera:
            needs.update((*VIDEO[self.codec], "videoconvert", "videorate", "videoscale", "v4l2sink"))
        if "audio" in self.tracks:
            needs.update(("rtpopusdepay", "opusdec", "audioconvert", "pipewiresink"))
        missing = sorted(name for name in needs if not Gst.ElementFactory.find(name))
        if missing:
            raise RuntimeError("Missing GStreamer elements: " + ", ".join(missing))
        self.local = local
        self.pipeline = Gst.Pipeline.new("phonebridge-webcam")
        self.rtc = Gst.ElementFactory.make("webrtcbin", "receiver")
        self.pipeline.add(self.rtc)
        self.rtc.set_property("bundle-policy", "max-bundle")
        self.rtc.set_property("latency", 90)
        bind_ice(self.rtc, local)
        self.candidates = []
        self.signals = [
            self.rtc.connect(
                "on-ice-candidate", lambda _r, index, line: self.candidates.append((index, line))
            ),
            self.rtc.connect("pad-added", self._track),
        ]
        self.error = ""
        self.video_frames = self.audio_buffers = 0
        self.video_size = ""
        self.branches = {}
        for kind in self.tracks:
            name, rate = (self.codec, 90000) if kind == "video" else ("OPUS", 48000)
            caps = Gst.Caps.from_string(
                f"application/x-rtp,media={kind},encoding-name={name},clock-rate={rate}"
            )
            self.rtc.emit("add-transceiver", GstWebRTC.WebRTCRTPTransceiverDirection.RECVONLY, caps)

    def _track(self, rtc, pad):
        try:
            caps = pad.get_current_caps()
            if not caps:
                raise RuntimeError("The phone sent a track without a format.")
            fmt = caps.get_structure(0)
            kind, codec = fmt.get_string("media"), fmt.get_string("encoding-name")
            if kind not in self.tracks or kind in self.branches:
                raise ValueError("Unexpected extra track.")
            queue = "queue max-size-buffers=8 max-size-time=0 max-size-bytes=0 leaky=downstream"
            if kind == "video" and codec == self.codec:
                stages = " ! ".join(VIDEO[codec])
                width, height = self.size
                desc = (
                    stages
                    + " ! videoconvert ! videoscale add-borders=true ! videorate ! "
                    + f"video/x-raw,format=YUY2,pixel-aspect-ratio=1/1,width={width},height={height},framerate={self.fps}/1 ! "
                    + queue
                    + " ! v4l2sink name=device sync=false async=false enable-last-sample=false"
                )
            elif kind == "audio" and codec.upper() == "OPUS":
                desc = (
                    "rtpopusdepay ! opusdec ! audioconvert ! audioresample ! audio/x-raw,format=S16LE,rate=48000,channels=1 ! "
                    + queue
                    + " ! pipewiresink name=device mode=provide sync=false async=false enable-last-sample=false"
                )
            else:
                raise ValueError("Unsupported negotiated media codec.")
            branch = Gst.parse_bin_from_description(desc, True)
            output = branch.get_by_name("device")
            if kind == "video":
                output.set_property("device", self.camera)
            else:
                props = Gst.Structure.new_empty("props")
                for key, value in {
                    "media.class": "Audio/Source",
                    "node.name": MIC,
                    "node.description": "PhoneBridge Microphone",
                    "node.virtual": "true",
                    "priority.session": "0",
                }.items():
                    props.set_value(key, value)
                output.set_property("stream-properties", props)

            def count(p, info):
                if kind == "video":
                    self.video_frames += 1
                    if not self.video_size:
                        actual = p.get_current_caps()
                        if actual:
                            f = actual.get_structure(0)
                            self.video_size = str(f.get_value("width")) + "×" + str(f.get_value("height"))
                else:
                    self.audio_buffers += 1
                return Gst.PadProbeReturn.OK

            output.get_static_pad("sink").add_probe(Gst.PadProbeType.BUFFER, count)
            self.branches[kind] = branch
            self.pipeline.add(branch)
            if (
                pad.link(branch.get_static_pad("sink")) != Gst.PadLinkReturn.OK
                or not branch.sync_state_with_parent()
            ):
                raise RuntimeError("Could not publish the virtual " + kind + " device.")
        except Exception as e:
            self.error = str(e)

    def answer(self, sdp, stopped):
        if self.pipeline.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
            raise RuntimeError("Could not start GStreamer WebRTC.")
        result, msg = GstSdp.SDPMessage.new_from_text(sdp)
        if result != GstSdp.SDPResult.OK:
            raise ValueError("Invalid session description.")
        rtc_promise(
            self.rtc,
            "set-remote-description",
            GstWebRTC.WebRTCSessionDescription.new(GstWebRTC.WebRTCSDPType.OFFER, msg),
        )
        reply = rtc_promise(self.rtc, "create-answer", None)
        answer = reply.get_value("answer")
        rtc_promise(self.rtc, "set-local-description", answer)
        deadline = time.monotonic() + 8
        while not stopped.is_set() and time.monotonic() < deadline:
            if self.rtc.get_property("ice-gathering-state") == GstWebRTC.WebRTCICEGatheringState.COMPLETE:
                break
            stopped.wait(0.05)
        # PyGObject exposes sdp as a borrowed field of its session description.
        description = self.rtc.get_property("local-description")
        local = description.sdp.as_text()
        sections = re.split(r"(?m)(?=^m=)", local)
        for i in range(1, len(sections)):
            lines = [s for s in sections[i].splitlines() if s and s != "a=end-of-candidates"]
            for index, line in self.candidates:
                # An empty ICE signal marks the end of gathering. An empty SDP attribute is invalid.
                if index == i - 1 and line and line.startswith("candidate:") and "a=" + line not in lines:
                    lines.append("a=" + line)
            sections[i] = "\r\n".join(lines) + "\r\n"
        result = "".join(sections)
        candidates(result, self.local)
        if result.count("a=recvonly") != len(self.tracks):
            raise RuntimeError("The receiver could not negotiate all selected inputs.")
        return result

    def check(self):
        msg = self.pipeline.get_bus().pop_filtered(Gst.MessageType.ERROR | Gst.MessageType.EOS)
        if msg:
            if msg.type == Gst.MessageType.ERROR:
                err, _ = msg.parse_error()
                raise RuntimeError("Linux media device: " + err.message)
            raise RuntimeError("The media stream ended.")
        if self.error:
            raise RuntimeError(self.error)
        if self.rtc.get_property("connection-state") == GstWebRTC.WebRTCPeerConnectionState.FAILED:
            raise RuntimeError("WebRTC lost the Wi-Fi Direct connection.")

    def close(self):
        self.pipeline.set_state(Gst.State.NULL)
        self.pipeline.get_state(3 * Gst.SECOND)
        for signal in self.signals:
            self.rtc.disconnect(signal)
        self.signals.clear()


def run(invite, stopped, status, progress=lambda receiver: None):
    # Captured media and the ephemeral invitation live only in process memory.
    if ctypes.CDLL(None, use_errno=True).prctl(4, 0, 0, 0, 0) != 0:  # Linux PR_SET_DUMPABLE
        raise OSError(ctypes.get_errno(), "Could not disable session core dumps")
    runtime = Path(os.environ["XDG_RUNTIME_DIR"])
    with (runtime / "phonebridge-webcam.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as e:
            raise RuntimeError("Another webcam session is already running.") from e
        with network(invite, stopped, status) as route:
            status("Authenticating the phone")
            with authenticated(invite, route) as sock:
                offer = read(sock)
                with contextlib.closing(Receiver(route[1], offer, invite.phone)) as receiver:
                    send(sock, {"answer": receiver.answer(offer["offer"], stopped)})
                    status("Waiting for media")
                    last = {kind: time.monotonic() for kind in receiver.tracks}
                    previous = {kind: 0 for kind in receiver.tracks}
                    published = False
                    while not stopped.wait(0.4):
                        receiver.check()
                        counts = {"video": receiver.video_frames, "audio": receiver.audio_buffers}
                        now = time.monotonic()
                        for kind in receiver.tracks:
                            if counts[kind] != previous[kind]:
                                previous[kind] = counts[kind]
                                last[kind] = now
                            elif now - last[kind] > 20:
                                raise TimeoutError(f"No {kind} arrived from the phone.")
                        if not published and all(counts[kind] for kind in receiver.tracks):
                            status("Streaming")
                            published = True
                        progress(receiver)
                        send(sock, {"ping": True})
                        if not read(sock).get("alive"):
                            raise ConnectionError("The phone ended the session.")
                    send(sock, {"stop": True})
