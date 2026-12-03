"""Exercise the existing audio worker against the harness's private Pulse/PipeWire output."""

import asyncio
import array
import json
import sys
import time


async def check(env, worker):
    assert env["PHONEBRIDGE_VIRTUAL_TEST"] == "1"
    assert env["PULSE_SERVER"].startswith("unix:" + env["XDG_RUNTIME_DIR"] + "/")
    proc = await asyncio.create_subprocess_exec(
        "python3",
        "-B",
        worker,
        env=env,
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.DEVNULL,
    )

    async def send(o):
        proc.stdin.write((json.dumps(o) + "\n").encode())
        await proc.stdin.drain()

    async def event(name, token, timeout):
        async with asyncio.timeout(timeout):
            while line := await proc.stdout.readline():
                data = json.loads(line)
                if data.get("token") == token and data["event"] == "error":
                    raise AssertionError(data["text"])
                if data.get("token") == token and data["event"] == name:
                    return data
            raise AssertionError("Ringtone worker exited")

    try:
        # Invalid/absent Pear selection falls back immediately without network access.
        cfg = {
            "source": "pear",
            "pearUrl": "",
            "start": 240,
            "fade": False,
            "volume": 55,
            "output": "auto",
        }
        await send({"op": "play", "mode": "ring", "token": 1, "config": cfg})
        result = await event("playing", 1, 5)
        assert "built-in ringtone" in result["text"].lower()
        async def pulse_rows(kind):
            cmd = await asyncio.create_subprocess_exec("pactl", "-f", "json", "list", kind, env=env, stdout=asyncio.subprocess.PIPE)
            rows = json.loads((await cmd.communicate())[0])
            assert cmd.returncode == 0
            return rows
        alerts = [s for s in await pulse_rows("sink-inputs") if s["properties"].get("application.id") == "dev.localworkbench.PhoneBridge.Ringtone"]
        assert len(alerts) == 1 and alerts[0]["properties"].get("media.role") in ("event", "Notification")
        stream = alerts[0]
        assert not stream["mute"] and not stream["corked"]
        sink = next(s for s in await pulse_rows("sinks") if str(s["index"]) == str(stream["sink"]))
        # Monitor this one fixture stream on the private sound server. No microphone is opened.
        monitor = await asyncio.create_subprocess_exec(
            "parec", "--raw", "--format=s16le", "--channels=1", "--rate=8000", "--latency-msec=50",
            "--device=" + sink["name"] + ".monitor", "--monitor-stream=" + str(stream["index"]),
            env=env, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
        )
        try:
            samples = array.array("h")
            samples.frombytes(await asyncio.wait_for(monitor.stdout.readexactly(32000), 5))
            if sys.byteorder != "little":
                samples.byteswap()
            assert max(map(abs, samples)) > 30, "Incoming alert stream contained no audible signal"
        finally:
            if monitor.returncode is None:
                monitor.terminate()
            await monitor.communicate()
        await send({"op": "stop"})
        await event("finished", 1, 2)
        print(
            "PASS one incoming alert stream, nonzero Pear fallback audio and immediate cancellation on a private output",
            flush=True,
        )
        started = time.monotonic()
        await send(
            {
                "op": "play",
                "mode": "preview",
                "token": 2,
                "config": {**cfg, "source": "builtin"},
            }
        )
        await event("playing", 2, 4)
        await event("finished", 2, 23)
        length = time.monotonic() - started
        assert 19.0 < length < 23.5, length
        print(
            f"PASS desktop ringtone preview completed in {length:.1f} seconds",
            flush=True,
        )
    finally:
        proc.stdin.close()
        await asyncio.wait_for(proc.wait(), 3)
