"""Own the phone companion's greeting audio. Requests and replies are newline JSON."""
import asyncio
import contextlib
import json
import math
import os
from pathlib import Path
import signal
import sys
import tempfile
import uuid

from ringtone_audio import cancelled, local_file, report, run, stop_process

from greeting_assets import LIBRARY, asset_path


def discard(key):
    path = asset_path(key)
    if path and path.parent == LIBRARY:
        path.unlink(missing_ok=True)


async def capture(path, seconds, stop, token):
    proc = await asyncio.create_subprocess_exec(
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "pulse",
        "-fragment_size", "1920", "-sample_rate", "24000", "-channels", "1",
        "-i", "default", "-t", str(seconds), "-c:a", "libopus", "-b:a", "48k", str(path),
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.DEVNULL, start_new_session=True)
    finished = asyncio.create_task(proc.wait())
    stopped = asyncio.create_task(stop.wait())
    try:
        report("recording", token=token)
        async with asyncio.timeout(seconds + 12):
            done, _ = await asyncio.wait((finished, stopped), return_when=asyncio.FIRST_COMPLETED)
            if stopped in done and proc.returncode is None:
                with contextlib.suppress(BrokenPipeError, ConnectionResetError):
                    proc.stdin.write(b"q\n")
                    await proc.stdin.drain()
            if await finished:
                raise ValueError("Recording failed. Check the selected microphone and try again.")
    finally:
        await stop_process(proc)
        await cancelled(stopped)
        await cancelled(finished)


async def prepare(msg, stop):
    token = msg["token"]
    source = msg["source"]
    try:
        LIBRARY.mkdir(mode=0o700, parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".preparing-", dir=LIBRARY) as tmp:
            out = Path(tmp) / "greeting.ogg"
            if source == "mic":
                await capture(out, max(1, min(600, int(msg["seconds"]))), stop, token)
            else:
                if source == "tts":
                    phrase = msg["text"].strip()
                    if not phrase or len(phrase) > 4000:
                        raise ValueError("Enter a greeting of up to 4,000 characters.")
                    original = Path(tmp) / "speech.wav"
                    await run(["espeak-ng", "-v", "en-us", "-s", "155", "-w", original, "--stdin"],
                              40, phrase.encode())
                elif source == "file":
                    original = local_file(msg["path"])
                    if not original:
                        raise ValueError("Choose a readable audio file on this computer.")
                else:
                    raise ValueError("Choose a greeting source.")
                await run(["ffmpeg", "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe",
                           "-i", original, "-map", "0:a:0", "-vn", "-map_metadata", "-1",
                           "-ac", "1", "-ar", "24000", "-c:a", "libopus", "-b:a", "48k", out], 120)
            raw = await run(["ffprobe", "-v", "error", "-show_entries", "format=duration",
                             "-of", "csv=p=0", out], 5)
            duration = float(raw.strip())
            if not math.isfinite(duration) or duration < .12:
                raise ValueError("No audio was captured. Try a longer recording.")
            key = uuid.uuid4().hex
            os.chmod(out, 0o600)
            os.replace(out, asset_path(key))
            report("asset", token=token, asset=key, duration=round(duration, 3))
    except (OSError, ValueError, TimeoutError, KeyError) as err:
        message = str(err) if isinstance(err, ValueError) and not isinstance(err, UnicodeError) else ""
        report("error", token=token, text=message or {
            "mic":"Could not record. Check your microphone and try again.",
            "file":"Could not read the audio. Choose another file.",
            "tts":"Could not generate speech. Check that espeak-ng is installed."
        }.get(source, "Unable to prepare greeting."))


async def main():
    os.umask(0o077)
    loop = asyncio.get_running_loop()
    reader = asyncio.StreamReader()
    transport, _ = await loop.connect_read_pipe(lambda: asyncio.StreamReaderProtocol(reader), sys.stdin)
    owner = asyncio.current_task()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, owner.cancel)
    task, stop, token = None, None, None
    try:
        while line := await reader.readline():
            msg = json.loads(line)
            if msg["op"] == "prepare":
                await cancelled(task)
                stop, token = asyncio.Event(), msg["token"]
                task = asyncio.create_task(prepare(msg, stop))
            elif msg["op"] == "discard":
                discard(msg.get("asset"))
            elif msg.get("token") == token:
                if msg["op"] == "stop" and stop:
                    stop.set()
                elif msg["op"] == "cancel":
                    await cancelled(task)
                    task = None
    finally:
        await cancelled(task)
        transport.close()


if __name__ == "__main__":
    with contextlib.suppress(asyncio.CancelledError, BrokenPipeError):
        asyncio.run(main())
