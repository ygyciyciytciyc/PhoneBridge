import asyncio
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

from hfp import AG, CALL, HandsFree


class HandsFreeTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.hfp=HandsFree()
        self.hfp.gateway="/gateway/fixture"
        self.ref="/gateway/fixture/call1"
        self.hfp.calls={self.ref:{"State":"incoming"}}
        self.tmp=tempfile.TemporaryDirectory()
        self.root=Path(self.tmp.name)
        self.greeting=self.root/"greeting.ogg"
        self.greeting.write_bytes(b"fixture")
        self.addCleanup(self.tmp.cleanup)

    async def test_unavailable_audio_leaves_call_ringing(self):
        self.hfp.nodes={"tx":"","rx":"phone-rx"}
        with patch.object(self.hfp,"endpoints",AsyncMock()),patch.object(self.hfp,"greeting",return_value=self.greeting),patch.object(self.hfp,"action",AsyncMock()) as action:
            with self.assertRaises(RuntimeError):
                await self.hfp.voicemail(self.ref,{},self.root,AsyncMock())
            action.assert_not_awaited()

    async def test_answer_waiting_call_uses_hold_and_answer(self):
        self.hfp.calls[self.ref]["State"]="waiting"
        self.hfp.calls["/gateway/fixture/call2"]={"State":"active"}
        with patch("hfp.dbcall",new_callable=AsyncMock) as call:
            await self.hfp.action("answer",self.ref,{})
            self.assertEqual(call.await_args.args[3:5],(AG,"HoldAndAnswer"))
            with self.assertRaises(ValueError):await self.hfp.action("hangup","/another/gateway/call1",{})

    async def test_greeting_and_beep_go_to_phone_tx_recording_to_phone_rx(self):
        self.hfp.nodes={"rx":"fixture-rx","tx":"fixture-tx","mic":"local-mic","speaker":"local-speaker"}
        launches=[];operations=[];saved=AsyncMock()
        async def action(op,*args):
            operations.append(op)
            if op=="answer":self.hfp.calls[self.ref]["State"]="active"
        async def spawn(*args,**kwargs):
            launches.append(args)
            if args[0]=="pw-record":Path(args[-1]).write_bytes(b"R"*100)
            process=AsyncMock();process.returncode=0;process.wait.return_value=0
            return process
        with patch.object(self.hfp,"greeting",return_value=self.greeting),patch.object(self.hfp,"endpoints",AsyncMock()),patch.object(self.hfp,"action",side_effect=action),patch("hfp.asyncio.create_subprocess_exec",side_effect=spawn):
            await self.hfp.voicemail(self.ref,{"beep":True,"seconds":12},self.root/"mail",saved)
            await self.hfp.mail
        self.assertEqual(operations,["answer","hangup"])
        self.assertEqual([(a[0],a[a.index("--target")+1]) for a in launches],[("pw-play","fixture-tx"),("pw-play","fixture-tx"),("pw-record","fixture-rx")])
        self.assertTrue(launches[1][-1].endswith("beep.ogg"));saved.assert_awaited_once()

    async def test_failed_greeting_returns_audio_to_the_handset(self):
        self.hfp.nodes={"tx":"phone-tx","rx":"phone-rx"}
        async def action(*args):self.hfp.calls[self.ref]["State"]="active"
        child=AsyncMock();child.returncode=1;child.wait.return_value=1
        with patch.object(self.hfp,"greeting",return_value=self.greeting),patch.object(self.hfp,"endpoints",AsyncMock()),patch.object(self.hfp,"action",side_effect=action),patch("hfp.asyncio.create_subprocess_exec",AsyncMock(return_value=child)),patch.object(self.hfp,"profile",AsyncMock()) as profile:
            await self.hfp.voicemail(self.ref,{},self.root,AsyncMock())
            await self.hfp.mail
        profile.assert_awaited_once_with(False)

    async def test_canceled_dial_is_not_replayed_when_ack_is_missing(self):
        from bridge import Bridge
        from store import Store
        store=Store(self.root/"state")
        try:
            bridge=Bridge(store,0,"127.0.0.1");bridge.ws=object();bridge.pub="fixture"
            bridge.request=AsyncMock(return_value=False)
            options={"number":"+12025550123"}
            self.assertFalse(await bridge.action("call.dial",options))
            self.assertFalse(await bridge.action("call.dial",options))
            bridge.request.assert_awaited_once()
        finally:store.db.close()
