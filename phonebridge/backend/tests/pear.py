"""Verify API ownership, restoration and clip fallback without contacting a media player."""

import asyncio
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "widget"))
from pear_ringtone import audition

PRIOR = "ABCDEFGHIJK"
TARGET = "abcdefghijk"


class Player:
    def __init__(self):
        self.ids = [PRIOR, TARGET]
        self.id = PRIOR
        self.pos = 509
        self.paused = True
        self.volume = 47
        self.actions = []

    async def api(self, op, **p):
        if op == "current":
            return {
                "videoId": self.id,
                "elapsedSeconds": self.pos,
                "isPaused": self.paused,
                "songDuration": 600,
            }
        if op == "volume.get":
            return {"state": self.volume, "isMuted": False}
        if op == "queue":
            return {
                "items": [
                    {"playlistPanelVideoRenderer": {"videoId": v}} for v in self.ids
                ]
            }
        self.actions.append((op, p))
        if op == "volume.set":
            self.volume = p["value"]
        if op == "select":
            self.id = self.ids[p["index"]]
            self.paused = False
        if op == "seek":
            self.pos = p["seconds"]
        if op == "pause":
            self.paused = True
        if op == "play":
            self.paused = False
        return {}


async def main():
    fake = Player()
    heard = []
    ok = await audition(
        "https://music.youtube.com/watch?v=" + TARGET,
        240,
        lambda: 12,
        False,
        "preview",
        0.1,
        lambda: heard.append(True),
        fake.api,
    )
    assert (
        ok
        and heard
        and (fake.id, fake.pos, fake.paused, fake.volume) == (PRIOR, 509, True, 47)
    )
    assert ("seek", {"seconds": 240}) in fake.actions
    fake = Player()
    active = asyncio.Event()
    work = asyncio.create_task(
        audition(
            "https://music.youtube.com/watch?v=" + TARGET,
            20,
            lambda: 22,
            False,
            "ring",
            20,
            active.set,
            fake.api,
        )
    )
    await active.wait()
    work.cancel()
    try:
        await work
    except asyncio.CancelledError:
        pass
    assert (fake.id, fake.pos, fake.paused, fake.volume) == (PRIOR, 509, True, 47)
    fake = Player()
    fake.ids = [PRIOR]
    assert not await audition(
        "https://music.youtube.com/watch?v=" + TARGET,
        0,
        lambda: 10,
        False,
        "preview",
        0.05,
        lambda: None,
        fake.api,
    )
    assert not fake.actions
    print(
        "PASS Pear queue selection, 240-second offset, volume restoration, cancellation and safe fallback"
    )


asyncio.run(main())
