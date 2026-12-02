"""Borrow a queued Pear track through the companion's loopback-only API adapter."""

import asyncio
import contextlib
import json
import os
import re
import time
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


async def request(op, **payload):
    path = (
        Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}"))
        / "phonebridge/control.sock"
    )
    async with asyncio.timeout(2.1):
        r, w = await asyncio.open_unix_connection(
            str(path), limit=3 * 1024 * 1024 + 1024
        )
        try:
            w.write(
                (json.dumps({"op": "pear." + op, "payload": payload}) + "\n").encode()
            )
            await w.drain()
            result = json.loads(await r.readline())
            if not result.get("ok"):
                raise ValueError("Pear operation unavailable")
            return result.get("data") or {}
        finally:
            w.close()
            await w.wait_closed()


def queue_ids(queue):
    rows = queue.get("items")
    if not isinstance(rows, list):
        return []
    result = []
    for row in rows:
        if not isinstance(row, dict):
            return []
        renderer = row.get("playlistPanelVideoRenderer", row)
        wrapper = row.get("playlistPanelVideoWrapperRenderer", {}).get(
            "primaryRenderer", {}
        )
        if wrapper:
            renderer = wrapper.get("playlistPanelVideoRenderer", {})
        result.append(renderer.get("videoId"))
    return result


async def audition(url, offset, volume, fade, mode, seconds, on_playing, api=request):
    """Return False to use the cached/local fallback. Restore only a still-owned track."""
    parsed = urlsplit(url)
    if parsed.hostname not in (
        "music.youtube.com",
        "www.youtube.com",
        "youtube.com",
        "youtu.be",
    ):
        return False
    target = (
        parse_qs(parsed.query).get("v")
        or [parsed.path[1:] if parsed.hostname == "youtu.be" else ""]
    )[0]
    if not re.fullmatch(r"[A-Za-z0-9_-]{11}", target):
        return False
    owns = False
    changed = False
    previous = {}
    initial_volume = None
    last_volume = None

    async def set_volume(level):
        nonlocal last_volume
        level = max(0, min(100, round(level)))
        if level != last_volume:
            await api("volume.set", value=level)
            last_volume = level

    try:
        # Only borrow a player whose selection and position can be restored.
        async with asyncio.timeout(2.6):
            previous, vol = await asyncio.gather(api("current"), api("volume.get"))
            prior = previous.get("videoId")
            if (
                not prior
                or "isPaused" not in previous
                or "elapsedSeconds" not in previous
                or vol.get("isMuted")
                or not isinstance(vol.get("state"), (float, int))
            ):
                return False
            initial_volume = vol["state"]
            if target != prior:
                ids = queue_ids(await api("queue"))
                if ids.count(prior) != 1 or ids.count(target) != 1:
                    return False
                owns = True
                await set_volume(0)
                await api("select", index=ids.index(target))
                changed = True
                for _ in range(7):
                    if (await api("current")).get("videoId") == target:
                        break
                    await asyncio.sleep(0.075)
                else:
                    return False
            owns = True
            await set_volume(0 if fade else volume())
            await api("seek", seconds=max(0, min(240, offset)))
            await api("play")
            for _ in range(8):
                current = await api("current")
                if (
                    current.get("videoId") == target
                    and current.get("isPaused") is False
                ):
                    break
                await asyncio.sleep(0.08)
            else:
                return False
        on_playing()
        began = time.monotonic()
        last_loop = began
        while mode == "ring" or time.monotonic() - began < seconds:
            await asyncio.sleep(0.35)
            status = await api("current")
            if status.get("videoId") != target or status.get("isPaused") is True:
                owns = False
                return True
            await set_volume(
                volume() * min(1, (time.monotonic() - began) / 1.8)
                if fade
                else volume()
            )
            duration = status.get("songDuration", 0)
            if mode == "ring" and (
                time.monotonic() - last_loop >= seconds
                or duration
                and status.get("elapsedSeconds", 0) >= duration - 0.65
            ):
                await api("seek", seconds=max(0, min(240, offset)))
                last_loop = time.monotonic()
        return True
    except (OSError, ValueError, TypeError, TimeoutError):
        return False
    finally:
        if owns and initial_volume is not None:
            with contextlib.suppress(OSError, ValueError, TypeError, TimeoutError):
                async with asyncio.timeout(2.4):
                    current = await api("current")
                    # An independent track change gives playback control back to the user.
                    if current.get("videoId") == target:
                        await api("pause")
                        if changed:
                            ids = queue_ids(await api("queue"))
                            if ids.count(previous["videoId"]) == 1:
                                await api(
                                    "select", index=ids.index(previous["videoId"])
                                )
                                for _ in range(5):
                                    if (await api("current")).get(
                                        "videoId"
                                    ) == previous["videoId"]:
                                        break
                                    await asyncio.sleep(0.08)
                        current = await api("current")
                        if current.get("videoId") == previous["videoId"]:
                            await api(
                                "seek", seconds=previous["elapsedSeconds"], restore=True
                            )
                            await api(
                                "pause"
                                if previous["isPaused"] or mode == "ring"
                                else "play"
                            )
                    live_volume = await api("volume.get")
                    if (
                        last_volume is not None
                        and live_volume.get("state") == last_volume
                    ):
                        await api("volume.set", value=initial_volume)
