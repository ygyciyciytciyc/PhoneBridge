"""Verify MPRIS ownership on a private session bus, including an intervening user action."""

import asyncio
import os
import sys
import tempfile
from pathlib import Path

from dbus_next import Message, MessageType, Variant
from dbus_next.aio import MessageBus

PLAYER = "org.mpris.MediaPlayer2.Player"
PATH = "/org/mpris/MediaPlayer2"


async def main():
    bus = await MessageBus().connect()
    await bus.request_name("org.mpris.MediaPlayer2.fixture")
    state = "Playing"
    track = "original"
    actions = []
    pauses = 0

    def metadata():
        return {
            "xesam:title": Variant("s", track),
            "mpris:trackid": Variant("o", "/fixture/" + track),
        }

    def signal():
        bus.send(
            Message.new_signal(
                PATH,
                "org.freedesktop.DBus.Properties",
                "PropertiesChanged",
                "sa{sv}as",
                [
                    PLAYER,
                    {
                        "PlaybackStatus": Variant("s", state),
                        "Metadata": Variant("a{sv}", metadata()),
                    },
                    [],
                ],
            )
        )

    def manual():
        nonlocal state, track
        state = "Playing"
        track = "manual"
        signal()

    def handle(m):
        nonlocal state, pauses
        if m.message_type != MessageType.METHOD_CALL or m.path != PATH:
            return False
        if m.member == "GetAll":
            return Message.new_method_return(
                m,
                "a{sv}",
                [
                    {
                        "Metadata": Variant("a{sv}", metadata()),
                        "PlaybackStatus": Variant("s", state),
                        "CanPause": Variant("b", True),
                    }
                ],
            )
        if m.interface == PLAYER and m.member in ("Pause", "Play"):
            actions.append((m.member, track))
            state = "Paused" if m.member == "Pause" else "Playing"
            signal()
            if m.member == "Pause":
                pauses += 1
                if pauses == 2:
                    asyncio.get_running_loop().call_later(0.1, manual)
            return Message.new_method_return(m)
        return False

    bus.add_message_handler(handle)
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(
            os.environ,
            XDG_RUNTIME_DIR=tmp,
            PHONEBRIDGE_VIRTUAL_TEST="1",
            DBUS_SYSTEM_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"],
        )
        proc = await asyncio.create_subprocess_exec(
            str(Path(sys.argv[1]).resolve()), env=env
        )
        assert not await asyncio.wait_for(proc.wait(), 19)
    assert actions == [
        ("Pause", "original"),
        ("Play", "original"),
        ("Pause", "original"),
        ("Pause", "manual"),
        ("Play", "manual"),
    ], actions
    print(
        "PASS MPRIS pause/resume, user takeover, preserved track and same-owner playback recovery after backend restart"
    )
    bus.disconnect()


asyncio.run(main())
