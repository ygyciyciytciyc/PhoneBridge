"""Private, stdin-owned audio worker for the Quickshell phone companion."""
import asyncio
import array
import sys
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import socket
import tempfile
from urllib.parse import parse_qs, unquote, urlsplit

from greeting_assets import asset_path
from pear_ringtone import audition as pear_audition

SOUNDS = Path(__file__).resolve().with_name("sounds")
CACHE = Path(os.environ.get("XDG_CACHE_HOME") or Path.home()/".cache")/"quickshell/phone-ringtone"
BUILTIN = SOUNDS/"ringtone.ogg"
PREPARE_TIMEOUT = 42
PREVIEW_SECONDS = 20
CALL_TONES = {"ringback": "Ringback", "request": "Video request", "connected": "Call connected",
              "ended": "Call ended", "beep": "Voicemail beep"}


def report(event, **fields):
    print(json.dumps({"event": event, **fields}, ensure_ascii=False), flush=True)


def song_url(value):
    """Only hand well-formed YouTube song/playlist URLs to the extractor."""
    try:
        parts = urlsplit(str(value).strip())
        host = (parts.hostname or "").lower()
        if parts.scheme != "https" or parts.username or parts.password:
            return ""
        args = parse_qs(parts.query)
        if host == "youtu.be":
            video = parts.path.strip("/")
        elif host in {"music.youtube.com", "youtube.com", "www.youtube.com", "m.youtube.com"}:
            video = args.get("v", [""])[0] if parts.path == "/watch" else ""
            playlist = args.get("list", [""])[0]
            if not video and parts.path in {"/playlist", "/watch"} and re.fullmatch(r"[A-Za-z0-9_-]{2,160}", playlist):
                return "https://music.youtube.com/playlist?list=" + playlist
        else:
            return ""
        return "https://music.youtube.com/watch?v=" + video if re.fullmatch(r"[A-Za-z0-9_-]{11}", video) else ""
    except ValueError:
        return ""


def local_file(value):
    try:
        text = str(value).strip()
        if text.startswith("file://"):
            url = urlsplit(text)
            if url.netloc not in {"", "localhost"}:
                return None
            text = unquote(url.path)
        path = Path(text).expanduser()
        return path if path.is_absolute() and path.is_file() and os.access(path, os.R_OK) else None
    except (OSError, ValueError, RuntimeError):
        return None


async def stop_process(proc):
    if proc is None or proc.returncode is not None:
        return
    with contextlib.suppress(ProcessLookupError):
        os.killpg(proc.pid, signal.SIGTERM)
    try:
        await asyncio.wait_for(proc.wait(), .7)
    except TimeoutError:
        with contextlib.suppress(ProcessLookupError):
            os.killpg(proc.pid, signal.SIGKILL)
        await proc.wait()


async def run(args, timeout, data=None):
    proc = await asyncio.create_subprocess_exec(*map(str, args), stdin=asyncio.subprocess.PIPE if data is not None else asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL, start_new_session=True)
    try:
        stdout, _ = await asyncio.wait_for(proc.communicate(data), timeout)
        if proc.returncode:
            raise OSError("Media command failed")
        return stdout
    finally:
        await stop_process(proc)


def classify(sink):
    active = sink.get("active_port") or ""
    ports = sink.get("ports") or []
    port = next((p for p in ports if p.get("name") == active), {})
    if port.get("availability") == "not available":
        return ""
    props = sink.get("properties") or {}
    text = " ".join((active, props.get("device.form_factor",""), sink.get("description",""), sink["name"])).casefold()
    if any(w in text for w in ("headphone", "headset", "earbud", "earphone", "handsfree")):
        return "headphones"
    if any(w in text for w in ("speaker", "line-out", "lineout", "hdmi", "s/pdif", "spdif")):
        return "speakers"
    return ""


async def outputs(mode):
    try:
        raw, name = await asyncio.gather(run(["pactl","-f","json","list","sinks"],2),run(["pactl","get-default-sink"],2))
        default = name.decode().strip()
        sinks = json.loads(raw)
    except (OSError, ValueError, TimeoutError):
        sinks, default = [], ""
    labels = {s["name"]:s.get("description") or s["name"] for s in sinks}
    if mode == "auto":
        return [default], " · "+labels[default] if default in labels else ""
    kinds = ("headphones","speakers") if mode == "both" else (mode,)
    found, missing = [], []
    for kind in kinds:
        options = [s for s in sinks if classify(s) == kind]
        options.sort(key=lambda s: (s["name"] == default, s.get("state") == "RUNNING",
                                    "speaker" in s.get("description","").lower()), reverse=True)
        if options:
            found.append(options[0]["name"])
        else:
            missing.append(kind)
    if found:
        names = list(dict.fromkeys(found))
        details = " · " + " + ".join(labels[n] for n in names)
        if missing:
            details += " · " + " and ".join(missing).capitalize() + " unavailable"
        return names, details
    return [default], " · Selected output unavailable, using automatic"


def pear_start_seconds(settings):
    return max(0, min(4 * 60, int(settings.get("start", 30))))


def clip_path(url, start, version=f"excerpt-v3-{PREVIEW_SECONDS}s"):
    key = hashlib.sha256(f"{version}\n{url}\n{start}".encode()).hexdigest()[:28]
    return CACHE/(key + ".ogg")


def ensure_cache():
    CACHE.mkdir(mode=0o700,parents=True,exist_ok=True)


async def prepare_clip(url, start):
    path = clip_path(url,start)
    if path.is_file() and path.stat().st_size:
        return path
    ensure_cache()
    with tempfile.TemporaryDirectory(prefix="prepare-",dir=CACHE) as tmp:
        tmp = Path(tmp)
        # Excerpt one song, or the first song from a playlist. Never change Pear's queue.
        await run(["yt-dlp","--ignore-config","--no-warnings","--no-progress","--no-cache-dir",
                   "--socket-timeout","5","--retries","1","--extractor-retries","1","--fragment-retries","1",
                   "--playlist-items","1","--format","bestaudio/best","--download-sections",f"*{start}-{start + PREVIEW_SECONDS}",
                   "--force-keyframes-at-cuts","--extract-audio","--audio-format","vorbis","--output",str(tmp/"clip.%(ext)s"),"--",url], PREPARE_TIMEOUT)
        clip = tmp/"clip.ogg"
        length = await run(["ffprobe","-v","error","-show_entries","format=duration","-of","csv=p=0",clip],3)
        if not .15 <= float(length.strip()) <= PREVIEW_SECONDS + .35:
            raise ValueError("Invalid excerpt length")
        os.chmod(clip,0o600)
        os.replace(clip,path)
    # Keep only recent completed excerpts. Other preparations use private subdirectories.
    for old in sorted(CACHE.glob("*.ogg"),key=lambda p:p.stat().st_mtime,reverse=True)[4:]:
        old.unlink(missing_ok=True)
    return path


ALERT_ID = "dev.localworkbench.PhoneBridge.Ringtone"


def alert_pcm(data, percent, fade, frame):
    """Apply the alert gain to stereo PCM itself. The audio session never starts muted."""
    samples = array.array("h"); samples.frombytes(data)
    if sys.byteorder != "little": samples.byteswap()
    gain = (max(0, min(100, percent)) / 100) ** 3
    fade_frames = 110400  # 2.3 seconds at 48 kHz
    if fade and frame < fade_frames:
        samples = array.array("h", (round(v * gain * min(1, (frame + i//2) / fade_frames)) for i,v in enumerate(samples)))
    elif gain != 1:
        samples = array.array("h", (round(v * gain) for v in samples))
    if sys.byteorder != "little": samples.byteswap()
    return samples.tobytes()


async def alert_player(path, sink, volume, fade, announce):
    """The incoming alert is an event stream, independent of media-player pause and volume commands."""
    decoder = output = None
    try:
        args = ["pacat", "--playback", "--raw", "--format=s16le", "--channels=2", "--rate=48000", "--latency-msec=80",
                "--client-name=Phone Companion", "--stream-name=PhoneBridge incoming ringtone", "--property=media.role=event",
                "--property=application.id="+ALERT_ID]
        if sink: args.append("--device="+sink)
        output = await asyncio.create_subprocess_exec(*args,stdin=asyncio.subprocess.PIPE,stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,start_new_session=True)
        decoder = await asyncio.create_subprocess_exec("ffmpeg","-nostdin","-hide_banner","-loglevel","error","-stream_loop","-1",
            "-i",str(path),"-vn","-ac","2","-ar","48000","-f","s16le","pipe:1",stdin=asyncio.subprocess.DEVNULL,
            stdout=asyncio.subprocess.PIPE,stderr=asyncio.subprocess.DEVNULL,start_new_session=True)
        frame = 0; ready = False
        while True:
            raw = await decoder.stdout.readexactly(7680)
            pcm = alert_pcm(raw,volume(),fade,frame);frame += len(raw)//4
            output.stdin.write(pcm);await output.stdin.drain()
            if output.returncode is not None: return False
            if not ready and frame >= 7680:
                announce();ready = True
    except (OSError,ValueError,asyncio.IncompleteReadError):
        return False
    finally:
        if output: await stop_process(output)
        if decoder:
            if decoder.returncode is None:
                with contextlib.suppress(ProcessLookupError): decoder.terminate()
            try: await asyncio.wait_for(decoder.communicate(),1)
            except TimeoutError:
                with contextlib.suppress(ProcessLookupError): decoder.kill()
                await decoder.communicate()


async def player(path, sink, loop, limit, volume, fade, announce):
    parent, child = socket.socketpair()
    proc = None
    writer = None
    args = ["mpv","--no-config","--load-scripts=no","--no-terminal","--no-video","--no-audio-display","--no-ytdl",
        "--ao=pulse","--audio-client-name=Phone Companion","--audio-buffer=0.1",
        "--volume="+str(0 if fade else volume()),"--input-ipc-client=fd://"+str(child.fileno())]
    if sink:
        args.append("--audio-device=pulse/"+sink)
    if loop:
        args.append("--loop-file=inf")
    try:
        proc = await asyncio.create_subprocess_exec(*args,"--",str(path),pass_fds=(child.fileno(),),
            stdin=asyncio.subprocess.DEVNULL,stdout=asyncio.subprocess.DEVNULL,stderr=asyncio.subprocess.DEVNULL,start_new_session=True)
        child.close()
        reader, writer = await asyncio.open_connection(sock=parent)
        async with asyncio.timeout(3):
            while line := await reader.readline():
                event = json.loads(line).get("event")
                if event == "playback-restart":
                    break
            else:
                raise OSError("Audio did not start")
        announce()
        clock = asyncio.get_running_loop()
        start = clock.time()
        previous = -1
        while proc.returncode is None and clock.time()-start < limit:
            gain = min(1,(clock.time()-start)/2.3) if fade else 1
            level = round(volume()*gain)
            if level != previous:
                writer.write((json.dumps({"command":["set_property","volume",level]})+"\n").encode())
                await writer.drain()
                previous = level
            try:
                await asyncio.wait_for(proc.wait(), .09)
            except TimeoutError:
                pass
        return True
    except (OSError, EOFError, ValueError, TimeoutError):
        return False
    finally:
        child.close()
        if writer:
            writer.close()
        else:
            parent.close()
        await stop_process(proc)


async def cancelled(task):
    if task:
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task


class Audio:
    def __init__(self):
        self.playback = None
        self.preparation = None
        self.preparing = None
        self.volume = 65

    def prepare(self, url, start, input_url):
        key = (url,start)
        self.input_url = input_url
        if self.preparing == key and self.preparation and not self.preparation.done():
            return self.preparation
        if self.preparation and not self.preparation.done():
            self.preparation.cancel()
        self.preparing = key
        async def work():
            try:
                path = await prepare_clip(url,start)
                report("prepared", url=self.input_url, start=start, ok=True, text="Pear excerpt ready")
                return path
            except (OSError,ValueError,TimeoutError):
                previous = clip_path(url, start, "excerpt-v2")
                if previous.is_file():
                    report("prepared", url=self.input_url, start=start, ok=False, text="Using the previously saved Pear excerpt")
                    return previous
                report("prepared", url=self.input_url, start=start, ok=False, text="Pear track unavailable · using the built-in ringtone")
                return None
        self.preparation = asyncio.create_task(work())
        return self.preparation

    async def play(self, msg):
        token, mode, cfg = msg["token"], msg["mode"], msg["config"]
        def status(event, text): report(event,token=token,text=text)
        try:
            ringtone = mode in {"preview", "ring"}
            greeting_preview = mode == "greeting-preview"
            if not (ringtone or greeting_preview or mode in CALL_TONES):
                return
            source = cfg.get("source","builtin")
            if not greeting_preview and source in {"silent", "phone"}:
                return
            limit = float("inf") if mode in {"ring", "ringback"} else PREVIEW_SECONDS
            label = ""
            greeting = msg.get("greeting") or {}
            if greeting_preview:
                path = asset_path(greeting.get("asset"))
                if not path or not path.is_file():
                    path = asset_path("preset:generic")
                    label = "Generic greeting"
                else:
                    label = str(greeting.get("name") or "Voicemail greeting")
                limit = max(15, float(greeting.get("duration") or 0) + 2)
            elif ringtone:
                override = msg.get("override","")
                path = local_file(override) if override else None
                if path:
                    label = "Contact ringtone"
                elif source == "local":
                    path = local_file(cfg.get("localPath",""))
                    label = "Local audio" if path else "File unavailable · built-in ringtone"
                elif source == "pear":
                    url = song_url(cfg.get("pearUrl",""))
                    start = pear_start_seconds(cfg)
                    path = clip_path(url,start) if url else None
                    if mode == "preview" and url and not path.is_file() and cfg.get("output","auto") == "auto":
                        if await pear_audition(url,start,lambda:self.volume,cfg.get("fade",True),mode,PREVIEW_SECONDS,
                                               lambda:status("playing","Pear Desktop")):
                            return
                    if url and not path.is_file():
                        task = self.prepare(url,start,cfg.get("pearUrl",""))
                        if mode == "preview":
                            status("loading","Preparing Pear audio…")
                            path = await asyncio.shield(task)
                        else:
                            # A new excerpt can take longer to prepare than the caller will ring.
                            previous = clip_path(url, start, "excerpt-v2")
                            path = previous if previous.is_file() else None
                    label = "Pear excerpt" if path else ("Pear audio unavailable" if url else "Invalid Pear URL" if cfg.get("pearUrl") else "No Pear track selected") + " · built-in ringtone"
                if not path:
                    path = BUILTIN
                label = label or "Built-in ringtone"
                if override and not local_file(override):
                    label = "Contact file unavailable · " + label
            else:
                path = SOUNDS/(mode + ".ogg")
                label = CALL_TONES[mode]
            sinks, routing = await outputs(cfg.get("output","auto"))
            ready = False
            def announce():
                nonlocal ready
                if not ready:
                    status("playing",label+routing);ready=True
            async def play_to_sinks(file, repeating, fade_in):
                if mode == "ring":
                    return await asyncio.gather(*(alert_player(file,s,lambda:self.volume,fade_in,announce) for s in sinks))
                return await asyncio.gather(*(player(file,s,repeating,limit,lambda:self.volume,fade_in,announce) for s in sinks))
            played = await play_to_sinks(path, ringtone or mode == "ringback", ringtone and cfg.get("fade",True))
            if greeting_preview and not any(played) and path != asset_path("preset:generic"):
                label = "Greeting unavailable · using Generic"
                played = await play_to_sinks(asset_path("preset:generic"),False,False)
            if greeting_preview and any(played) and greeting.get("beep", True):
                played = await play_to_sinks(SOUNDS/"beep.ogg",False,False)
            if ringtone and not any(played) and path != BUILTIN and not ready:
                label = "Audio file could not play · built-in ringtone"
                played = await play_to_sinks(BUILTIN,True,cfg.get("fade",True))
            if not any(played):
                status("error","Audio output could not play. Check the selected device.")
            elif not all(played):
                status("notice","One selected output could not play")
        except (OSError,ValueError,KeyError,TimeoutError) as err:
            status("error","Ringtone playback unavailable")
        finally:
            report("finished",token=token)

    async def command(self,msg):
        op = msg.get("op")
        if op == "prepare":
            url = song_url(msg.get("url",""))
            if url: self.prepare(url, pear_start_seconds(msg), msg["url"])
            else: report("invalid",text="Enter a YouTube Music song or playlist URL.")
        elif op == "level":
            self.volume = max(0,min(100,int(msg["volume"])))
        elif op in {"stop","play"}:
            await cancelled(self.playback);self.playback=None
            if op == "play":
                self.volume = max(0,min(100,int(msg["config"].get("volume",65))))
                self.playback=asyncio.create_task(self.play(msg))


async def main():
    import sys
    loop=asyncio.get_running_loop()
    reader=asyncio.StreamReader()
    transport,_=await loop.connect_read_pipe(lambda:asyncio.StreamReaderProtocol(reader),sys.stdin)
    task=asyncio.current_task()
    for sig in (signal.SIGTERM,signal.SIGINT):
        loop.add_signal_handler(sig,task.cancel)
    audio=Audio()
    try:
        while line := await reader.readline():
            try:
                await audio.command(json.loads(line))
            except (ValueError,TypeError,KeyError):
                report("invalid",text="Invalid audio settings")
    finally:
        await cancelled(audio.playback)
        await cancelled(audio.preparation)
        transport.close()

if __name__=="__main__":
    with contextlib.suppress(asyncio.CancelledError,BrokenPipeError):
        asyncio.run(main())
