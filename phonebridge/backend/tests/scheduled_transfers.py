"""Exercise the desktop queue against an authenticated synthetic handset and real local files."""
import asyncio
import json
from pathlib import Path
import tempfile
import time
from urllib.parse import parse_qs, urlparse
import lan


async def run():
    with tempfile.TemporaryDirectory() as work:
        lab=lan.Lab(work)
        await lab.start()
        try:
            invite=(await lab.local("invite"))["url"]
            await lab.attach(parse_qs(urlparse(invite).query)["key"][0])
            phone=(await lab.local("files.status"))["connectedPhoneId"]
            payload=Path(work)/"scheduled.bin"
            payload.write_bytes(b"phonebridge scheduled data")
            base=dict(paths=[str(payload)],phone=phone,timing="ready",priority="normal")
            async def add(**changes):
                result=await lab.local("files.queue.add",dict(base,**changes))
                assert result["ok"],result
                return result["id"]
            async def row(item):
                return next(r for r in (await lab.local("files.status"))["queue"] if r["id"]==item)
            async def wait_for(check):
                async with asyncio.timeout(14):
                    while not await check():await asyncio.sleep(.05)
            async def waiting(item,text):
                return text in (await row(item)).get("waiting","")
            async def until(kind):
                async with asyncio.timeout(12):
                    while True:
                        msg=json.loads(await lab.ws.recv())
                        if msg["type"]==kind:return msg
            async def report(**changes):
                conditions=dict(hold="",free=10000,chargeFrom=0,unmetered=True,overnight=False)
                conditions.update(changes)
                assert await lab.packet("device.status",{"queueConditions":conditions})
            async def ack(msg):
                await lab.ws.send(json.dumps(lan.frame("ack",{"ref":msg["id"],"ok":True,"reason":"accepted"})))

            future=await add(timing="at",at=int(time.time()*1000)+3600000,priority="high")
            await lab.ws.close();await lab.stop();await lab.start()
            assert (await row(future))["timing"]=="at"
            await lab.attach()
            assert not (await lab.local("files.queue.add",dict(base,priority="invalid")))["ok"]
            low=await add(priority="low");high=await add(priority="high");night=await add(timing="overnight")
            await report(chargeFrom=1)
            await wait_for(lambda: waiting(high,"charging"))
            await report(free=2)
            await wait_for(lambda: waiting(low,"storage"))
            await report(hold="Waiting for the phone to cool")
            await wait_for(lambda: waiting(high,"cool"))
            await report()
            begin=await until("share.begin")
            assert (await row(high))["started"] and begin["payload"]["queuedUnmetered"]
            await report(hold="Waiting for the phone to cool")
            await until("share.abort")
            await wait_for(lambda: waiting(high,"cool"))
            assert not (await row(high)).get("started") and not (await row(high)).get("review")
            assert (await lab.local("files.queue.cancel",{"id":low}))["ok"]
            await report()
            begin=await until("share.begin");await ack(begin)
            chunk=await until("share.chunk");await ack(chunk)
            await ack(await until("share.endFile"));await ack(await until("share.commit"))
            async def done():return high not in [r["id"] for r in (await lab.local("files.status"))["queue"]]
            await wait_for(done)
            await wait_for(lambda: waiting(night,"overnight"))
            payload.write_bytes(b"a different source")
            await report(overnight=True)
            async def changed():return "changed" in (await row(night)).get("review","")
            await wait_for(changed)
            assert (await lab.local("files.queue.cancel",{"id":night}))["ok"]
            assert (await lab.local("files.queue.cancel",{"id":future}))["ok"]
            assert not (await lab.local("files.status"))["queue"]
            await lab.ws.close()
        finally:
            await lab.stop();lab.log.close()


if __name__=="__main__":asyncio.run(run())
