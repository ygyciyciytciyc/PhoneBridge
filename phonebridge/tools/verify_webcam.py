"""Run an explicitly authorized live Galaxy webcam test. Retain only counters and format names."""

import argparse
import json
import os
from pathlib import Path
import selectors
import subprocess as sp
import sys
import threading
import time

from galaxy_usb import usb_serial

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "desktop/webcam"))
from direct import Invitation
from receiver import MIC, run

PKG = "dev.localworkbench.phonebridge.webcam"


def microphone_bytes():
    p = sp.Popen(
        [
            "parec",
            "--raw",
            "--device=" + MIC,
            "--channels=1",
            "--rate=48000",
            "--format=s16le",
            "--latency-msec=30",
        ],
        stdout=sp.PIPE,
        stderr=sp.DEVNULL,
    )
    try:
        with selectors.DefaultSelector() as sel:
            sel.register(p.stdout, selectors.EVENT_READ)
            if not sel.select(8):
                raise TimeoutError("The virtual microphone did not publish samples.")
            return len(os.read(p.stdout.fileno(), 4096))
    finally:
        p.terminate()
        p.wait(timeout=5)


def check(codec, camera, video=True, audio=True, size="1280x720", fps=30):
    serial = usb_serial()
    args = [
        "adb",
        "-s",
        serial,
        "shell",
        "am",
        "instrument",
        "-w",
        "-r",
        "-e",
        "physical",
        "true",
        "-e",
        "codec",
        codec,
        "-e",
        "camera",
        camera,
        "-e",
        "size",
        size,
        "-e",
        "fps",
        str(fps),
        "-e",
        "video",
        str(video).lower(),
        "-e",
        "audio",
        str(audio).lower(),
        "-e",
        "class",
        PKG + ".WebcamDeviceTest#streamForDesktop",
        PKG + ".test/androidx.test.runner.AndroidJUnitRunner",
    ]
    p = sp.Popen(args, stdout=sp.PIPE, stderr=sp.STDOUT)

    def wait_invitation():
        pending = b""
        safe = []
        with selectors.DefaultSelector() as sel:
            sel.register(p.stdout, selectors.EVENT_READ)
            until = time.monotonic() + 38
            while time.monotonic() < until:
                if not sel.select(1):
                    continue
                chunk = os.read(p.stdout.fileno(), 8192)
                if not chunk:
                    break
                pending += chunk
                while b"\n" in pending:
                    raw, pending = pending.split(b"\n", 1)
                    line = raw.decode(errors="replace").strip()
                    if "webcamInvitation=" in line:
                        return Invitation.parse(line.split("webcamInvitation=", 1)[1])
                    if "unsupported=" in line:
                        return None
                    if "Error" in line or "Exception" in line or "Wi-Fi" in line or "permission" in line:
                        safe.append(line[:180])
        raise RuntimeError("The Android webcam session did not start. " + " ".join(safe[-4:]))

    stopped = threading.Event()
    try:
        invite = wait_invitation()
        if invite is None:
            print(json.dumps({"codec": codec, "phoneHardwareAvailable": False}))
            return
        print("Phone prepared its direct group.", file=sys.stderr, flush=True)
        evidence = {"codec": codec if video else None, "capture": camera if video else None}

        def progress(r):
            if (video and r.video_frames < 12) or (audio and r.audio_buffers < 12):
                return
            if video:
                sp.run(
                    [
                        "v4l2-ctl",
                        "--device",
                        r.camera,
                        "--stream-mmap=3",
                        "--stream-count=4",
                        "--stream-to=/dev/null",
                    ],
                    capture_output=True,
                    timeout=10,
                    check=True,
                )
                assert r.video_size == size.replace("x", "×"), "Wrong virtual camera dimensions."
                details = sp.check_output(["v4l2-ctl", "--device", r.camera, "--get-parm"], text=True)
                assert f"({fps}/1)" in details, "Wrong virtual camera frame rate."
                evidence.update(
                    cameraDevice=r.camera,
                    dimensions=r.video_size,
                    fps=fps,
                    videoFrames=r.video_frames,
                    v4l2FramesRead=4,
                )
            if audio:
                count = microphone_bytes()
                assert count > 0, "No PCM received"
                evidence.update(audioBuffers=r.audio_buffers, pipeWireBytesRead=count)
            stopped.set()

        run(invite, stopped, lambda text: print(text, file=sys.stderr, flush=True), progress)
        tail = p.communicate(timeout=15)[0].decode(errors="replace")
        assert "OK (1 test)" in tail and "FAILURES" not in tail, (
            "Android did not confirm streaming and teardown."
        )
        if video:
            assert "liveBitrateMbps=2" in tail, "The live bitrate control was not verified."
            evidence["liveBitrateMbps"] = 2
        print(json.dumps(evidence))
    finally:
        stopped.set()
        if p.poll() is None:
            # This test exclusively owns the dedicated app; release its radio and sensors on failures.
            try:
                p.wait(timeout=3)
            except sp.TimeoutExpired:
                sp.run(["adb", "-s", serial, "shell", "am", "force-stop", PKG], timeout=8, check=True)
                p.wait(timeout=12)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--codec", choices=["H264", "H265", "AV1"], default="H264")
    parser.add_argument("--capture", choices=["CameraX", "Camera2"], default="CameraX")
    parser.add_argument(
        "--size", choices=["640x480", "1280x720", "1920x1080", "3840x2160"], default="1280x720"
    )
    parser.add_argument("--fps", type=int, choices=[15, 24, 30, 60], default=30)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--audio-only", action="store_true")
    group.add_argument("--video-only", action="store_true")
    a = parser.parse_args()
    check(a.codec, a.capture, not a.audio_only, not a.video_only, a.size, a.fps)
