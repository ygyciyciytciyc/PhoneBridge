"""Run production audio code on a private PipeWire server with four synthetic endpoints."""

import asyncio
import contextlib
import json
import math
import os
import shutil
import signal
import struct
import subprocess as sp
import sys
import tempfile
import time
import wave
from pathlib import Path

from ringtone import check as check_ringtone
from call_owner import check as check_call_owner


def tone(path, hz, seconds):
    with wave.open(str(path), "wb") as w:
        w.setparams((1, 2, 48000, 0, "NONE", "not compressed"))
        w.writeframes(
            b"".join(
                struct.pack("<h", int(6000 * math.sin(2 * math.pi * hz * i / 48000)))
                for i in range(int(seconds * 48000))
            )
        )


def main():
    if "DBUS_SESSION_BUS_ADDRESS" not in os.environ:
        raise RuntimeError("Start this integration test with dbus-run-session")
    exe = Path(sys.argv[1]).resolve()
    with (
        tempfile.TemporaryDirectory(prefix="phonebridge-audio-") as tmp,
        contextlib.ExitStack() as stack,
    ):
        root = Path(tmp)
        run = root / "run"
        run.mkdir(mode=0o700)
        cfg = root / "config"
        (cfg / "pipewire/pipewire.conf.d").mkdir(parents=True)
        if sys.argv[2:] == ["--call-owner"]:
            policy = Path(__file__).resolve().parents[1] / "wireplumber"
            for dest, name in ((cfg / "wireplumber/wireplumber.conf.d", "91-phonebridge-call-owner.conf"),
                               (root / "data/wireplumber/scripts", "phonebridge-call-owner.lua")):
                dest.mkdir(parents=True)
                shutil.copyfile(policy / name, dest / name)
        sounds = cfg / "quickshell/CallApp/sounds"
        sounds.mkdir(parents=True)
        for name, f in (("beep.ogg", 1200), ("voicemail-generic.ogg", 800)):
            tone(sounds / name, f, 0.22)
        sourceNames = ("alsa_input.fixture", "bluez_input.02_00_00_00_00_01.hfp")
        sinkNames = ("alsa_output.fixture", "bluez_output.02_00_00_00_00_01.hfp")
        nulls = []
        for i, name in enumerate(sinkNames):
            nulls.append(
                '{ factory = adapter args = { factory.name = support.null-audio-sink node.name = "'
                + name
                + '" media.class = '
                + "Audio/Sink"
                + " audio.position = [ MONO ] adapter.auto-port-config = { mode = dsp monitor = true position = preserve } } }"
            )
        loopbacks = []
        for i, name in enumerate(sourceNames):
            loopbacks.append(
                "{ name = libpipewire-module-loopback args = { audio.position = [ MONO ] "
                + "capture.props = { media.class = Audio/Sink node.name = fixture_feed_"
                + str(i)
                + " audio.position = [ MONO ] } "
                + "playback.props = { media.class = Audio/Source node.name = "
                + name
                + " audio.position = [ MONO ] } } }"
            )
        (cfg / "pipewire/pipewire.conf.d/99-test.conf").write_text(
            "context.objects = [\n"
            + "\n".join(nulls)
            + "\n]\ncontext.modules = [\n"
            + "\n".join(loopbacks)
            + "\n]\n"
        )
        env = dict(
            os.environ,
            XDG_RUNTIME_DIR=str(run),
            PIPEWIRE_RUNTIME_DIR=str(run),
            PIPEWIRE_REMOTE="pipewire-0",
            XDG_STATE_HOME=str(root / "state"),
            XDG_CONFIG_HOME=str(cfg),
            XDG_DATA_HOME=str(root / "data"),
            XDG_CACHE_HOME=str(root / "cache"),
            GIO_USE_VFS="local",
            GST_REGISTRY_1_0=str(root / "gst-registry.bin"),
            DBUS_SYSTEM_BUS_ADDRESS="unix:path=" + str(run / "no-system-bus"),
            PHONEBRIDGE_VIRTUAL_TEST="1",
            QT_FORCE_STDERR_LOGGING="1",
        )
        host_registry = Path.home() / ".cache/gstreamer-1.0/registry.x86_64.bin"
        if host_registry.is_file():
            shutil.copyfile(host_registry, root / "gst-registry.bin")
        env["PULSE_SERVER"] = "unix:" + str(run / "pulse/native")
        for key in ("WIREPLUMBER_CONFIG_DIR", "PIPEWIRE_CONFIG_DIR", "PIPEWIRE_PROPS"):
            env.pop(key, None)

        def start(name, args):
            log = stack.enter_context((root / (name + ".log")).open("w+"))
            p = sp.Popen(args, env=env, stdout=log, stderr=log)

            def stop():
                if p.poll() is None:
                    p.terminate()
                    try:
                        p.wait(2)
                    except sp.TimeoutExpired:
                        p.kill()
                        p.wait()

            stack.callback(stop)
            return p

        pw = start("pipewire", ["pipewire"])
        for _ in range(100):
            if (run / "pipewire-0").exists():
                break
            if pw.poll() is not None:
                raise RuntimeError("Private PipeWire did not start")
            time.sleep(0.025)
        if sys.argv[2:] == ["--call-owner"]: env["WIREPLUMBER_DEBUG"] = "3"
        start("policy", ["wireplumber", "--profile", "policy"])
        time.sleep(0.5)
        if sys.argv[2:] == ["--automation"]:
            from automation_audio import check
            check(exe, env, root, stack, start, sourceNames, sinkNames)
            return 0
        if sys.argv[2:] == ["--call-owner"]:
            try: check_call_owner(exe, env, stack, sinkNames[0], sourceNames[0])
            except BaseException:
                log = (root / "policy.log").read_text()
                print("\n".join(l for l in log.splitlines() if "phonebridge-call" in l or "s-phonebridge-call" in l)[-2300:], file=sys.stderr)
                print(log[-1300:], file=sys.stderr)
                raise
            return 0
        for i, n in enumerate(sourceNames):
            # The input side of these null adapters is fed explicitly by name.
            file = root / ("fixture" + str(i) + ".wav")
            tone(file, (310, 670)[i], 24)
            start(
                "tone" + str(i),
                [
                    "pw-play",
                    "--properties",
                    json.dumps({"node.dont-fallback": True}),
                    "--target",
                    "fixture_feed_" + str(i),
                    str(file),
                ],
            )
        taps = []
        for i, name in enumerate(sinkNames):
            f = root / ("monitor-" + str(i) + ".wav")
            proc = start(
                "monitor" + str(i),
                [
                    "pw-record",
                    "--properties",
                    json.dumps(
                        {
                            "stream.capture.sink": True,
                            "node.dont-fallback": True,
                            "node.dont-reconnect": True,
                        }
                    ),
                    "--target",
                    name,
                    "--channels",
                    "1",
                    "--format",
                    "s16",
                    "--rate",
                    "48000",
                    str(f),
                ],
            )
            taps.append((proc, f))
        try:
            result = sp.run([exe, root], env=env, timeout=35, check=False)
        except sp.TimeoutExpired:
            result = sp.CompletedProcess([exe], 124)
        if not result.returncode:
            for proc, f in taps:
                proc.send_signal(signal.SIGINT)
                proc.wait(3)

            def spectral_peak(path, hz):
                with wave.open(str(path)) as w:
                    rate = w.getframerate()
                    samples = w.readframes(w.getnframes())
                pcm = struct.unpack("<" + "h" * (len(samples) // 2), samples)
                length = rate // 20
                cosine = [math.cos(2 * math.pi * hz * i / rate) for i in range(length)]
                sine = [math.sin(2 * math.pi * hz * i / rate) for i in range(length)]
                amplitudes = []
                for off in range(0, len(pcm) - length, length):
                    chunk = pcm[off : off + length]
                    real = sum(x * c for x, c in zip(chunk, cosine))
                    imag = sum(x * s for x, s in zip(chunk, sine))
                    amplitudes.append(2 * math.hypot(real, imag) / (length * 32768))
                return max(amplitudes, default=0)

            for hz in (800, 1200):
                remote = spectral_peak(taps[1][1], hz)
                local = spectral_peak(taps[0][1], hz)
                assert remote > 0.04 and local < 0.02, (hz, remote, local)
            recording = next(
                f
                for f in (root / "state/voicemail").glob("*.wav")
                if f.name != "99999.wav"
            )
            assert (
                spectral_peak(recording, 670) > 0.05
                and spectral_peak(recording, 310) < 0.02
            )
            print(
                "PASS greeting and beep measured on remote uplink only; recording contains the remote source, not the microphone",
                flush=True,
            )
            start("pulse", ["pipewire-pulse"])
            for _ in range(60):
                if (run / "pulse/native").exists():
                    break
                time.sleep(0.025)
            project = Path(__file__).resolve().parents[2]
            original = project / "verification/native-backup/CallApp"
            if original.is_dir():
                import re

                stage = root / "widget"
                stage.mkdir()
                patch = project / "backend/widget.patch"
                for name in re.findall(
                    r"^--- a/(.+)$", patch.read_text(), re.MULTILINE
                ):
                    shutil.copyfile(original / name, stage / name)
                sp.run(
                    ["patch", "-s", "--batch", "--forward", "-p1", "-i", patch],
                    cwd=stage,
                    check=True,
                )
                shutil.copyfile(
                    original / "greeting_assets.py", stage / "greeting_assets.py"
                )
                shutil.copyfile(
                    project / "backend/widget/pear_ringtone.py",
                    stage / "pear_ringtone.py",
                )
                (stage / "sounds").symlink_to(
                    original / "sounds", target_is_directory=True
                )
                worker = stage / "ringtone_audio.py"
                sp.run(["patch","-s","--batch","--forward","-p1","-i",project/"backend/ringtone-alert.patch"],cwd=stage,check=True)
            else:
                worker = project.parent / "quickshell/CallApp/ringtone_audio.py"
            asyncio.run(check_ringtone(env, worker))
        if result.returncode:
            for n in ("tone0", "tone1", "policy", "pipewire"):
                print(
                    n + ": " + (root / (n + ".log")).read_text()[-1400:],
                    file=sys.stderr,
                )
        return result.returncode


if __name__ == "__main__":
    sys.exit(main())
