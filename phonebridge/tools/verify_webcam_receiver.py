"""Exercise the Linux WebRTC receiver and consumer devices with a generated AV1 pattern and tone."""

import argparse
import json
from pathlib import Path
import subprocess
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "desktop/webcam"))
from receiver import Gst, GstSdp, GstWebRTC, Receiver, bind_ice, rtc_promise
from verify_webcam import microphone_bytes


def check(client):
    sender = Gst.parse_launch(
        "webrtcbin name=send bundle-policy=max-bundle "
        "videotestsrc is-live=true pattern=ball ! video/x-raw,format=I420,width=320,height=240,framerate=15/1 ! "
        "av1enc usage-profile=realtime cpu-used=8 lag-in-frames=0 keyframe-max-dist=15 ! av1parse ! "
        "rtpav1pay pt=96 ! application/x-rtp,media=video,clock-rate=90000,encoding-name=AV1,payload=96 ! send. "
        "audiotestsrc is-live=true volume=0.08 ! audioconvert ! opusenc ! rtpopuspay pt=97 ! "
        "application/x-rtp,media=audio,clock-rate=48000,encoding-name=OPUS,payload=97 ! send."
    )
    rtc = sender.get_by_name("send")
    bind_ice(rtc, "127.0.0.1")
    for index in range(2):
        tx = rtc.get_static_pad(f"sink_{index}").get_property("transceiver")
        tx.set_property("direction", GstWebRTC.WebRTCRTPTransceiverDirection.SENDONLY)
    receiver = None
    try:
        sender.set_state(Gst.State.PLAYING)
        until = time.monotonic() + 8
        while not all(rtc.get_static_pad(f"sink_{i}").get_current_caps() for i in range(2)):
            if time.monotonic() > until:
                raise TimeoutError("The synthetic inputs did not start.")
            time.sleep(0.05)
        reply = rtc_promise(rtc, "create-offer", None)
        description = reply.get_value("offer")
        rtc_promise(rtc, "set-local-description", description)
        until = time.monotonic() + 8
        while rtc.get_property("ice-gathering-state") != GstWebRTC.WebRTCICEGatheringState.COMPLETE:
            if time.monotonic() > until:
                raise TimeoutError("Loopback ICE gathering timed out.")
            time.sleep(0.05)
        local = rtc.get_property("local-description")
        offer = local.sdp.as_text()
        receiver = Receiver(
            "127.0.0.1",
            dict(offer=offer, codec="AV1", video=True, audio=True, fps=15, width=320, height=240),
            "127.0.0.1",
        )
        answer = receiver.answer(offer, threading.Event())
        result, message = GstSdp.SDPMessage.new_from_text(answer)
        assert result == GstSdp.SDPResult.OK
        rtc_promise(
            rtc,
            "set-remote-description",
            GstWebRTC.WebRTCSessionDescription.new(GstWebRTC.WebRTCSDPType.ANSWER, message),
        )
        until = time.monotonic() + 18
        while receiver.video_frames < 12 or receiver.audio_buffers < 12:
            receiver.check()
            if time.monotonic() > until:
                raise TimeoutError(
                    f"Received {receiver.video_frames} video frames and {receiver.audio_buffers} audio buffers."
                )
            time.sleep(0.1)
        subprocess.run(
            [
                "v4l2-ctl",
                "--device",
                receiver.camera,
                "--stream-mmap=3",
                "--stream-count=4",
                "--stream-to=/dev/null",
            ],
            capture_output=True,
            timeout=8,
            check=True,
        )
        nbytes = microphone_bytes()
        assert nbytes > 0, "The virtual microphone delivered no samples."
        if client:
            subprocess.run(client, check=True, timeout=60)
        print(
            json.dumps(
                dict(
                    codec="AV1",
                    source="generated",
                    dimensions=receiver.video_size,
                    videoFrames=receiver.video_frames,
                    v4l2FramesRead=4,
                    audioBuffers=receiver.audio_buffers,
                    pipeWireBytesRead=nbytes,
                )
            )
        )
    finally:
        if receiver:
            receiver.close()
        sender.set_state(Gst.State.NULL)
        sender.get_state(3 * Gst.SECOND)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--client",
        nargs=argparse.REMAINDER,
        help="Optional local capture-client check to run during the stream",
    )
    check(parser.parse_args().client)
