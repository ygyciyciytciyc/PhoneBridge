"""Exercise the existing audio worker against the harness's private Pulse/PipeWire output."""

import asyncio
import json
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
            "volume": 10,
            "output": "auto",
        }
        await send({"op": "play", "mode": "ring", "token": 1, "config": cfg})
        result = await event("playing", 1, 5)
        assert "built-in ringtone" in result["text"].lower()
        await send({"op": "stop"})
        await event("finished", 1, 2)
        print(
            "PASS real ringtone engine start, Pear local fallback and immediate cancellation on an isolated output",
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
