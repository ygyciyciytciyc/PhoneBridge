"""Exercise the desktop panel's native operations with an isolated, authenticated phone fixture."""
import asyncio
import base64
import hashlib
import json
from pathlib import Path
import tempfile
from urllib.parse import parse_qs, urlparse
import lan


async def run():
    with tempfile.TemporaryDirectory(prefix="phonebridge-sharing-") as directory:
        lab=lan.Lab(directory)
        await lab.start()
        try:
            assert not (await lab.local("status"))["connected"]
            assert (await lab.local("files.status"))["engine"]=="classic"
            assert not (await lab.local("files.engine.set",{"engine":"unknown"}))["ok"]
            assert (await lab.local("files.engine.set",{"engine":"enhanced"}))["ok"]
            assert (await lab.local("files.status"))["engine"]=="enhanced"
            assert (await lab.local("files.engine.set",{"engine":"classic"}))["ok"]
            assert (await lab.local("files.status"))["maxFiles"]==256
            for invalid in [0,-1,2049,2.1,True,"1500"]:
                assert not (await lab.local("files.limit.set",{"maxFiles":invalid}))["ok"]
            assert (await lab.local("files.limit.set",{"maxFiles":1500}))["ok"]
            assert (await lab.local("files.status"))["maxFiles"]==1500
            assert await lab.local("files.network")==dict(enabled=True,mobile="ask")
            assert (await lab.local("files.network.set",{"enabled":False,"mobile":"block"}))["ok"]
            assert (await lab.local("files.status"))["network"]==dict(enabled=False,mobile="block")
            assert not (await lab.local("files.network.set",{"enabled":True,"mobile":"bogus"}))["ok"]
            assert (await lab.local("files.network.set",{"enabled":True,"mobile":"ask"}))["ok"]
            assert not (await lab.local("files.pick"))["ok"]
            assert not (await lab.local("files.cancelSend"))["ok"]
            assert not (await lab.local("files.folder"))["ok"]  # never open a host folder in isolation
            assert not (await lab.local("clipboard.allow",{"enabled":True}))["ok"]
            assert (await lab.local("files.name",{"name":"Panel test PC"}))["ok"]
            assert (await lab.local("files.discovery.set",{"enabled":False}))["ok"]
            assert not (await lab.local("files.discovery"))["enabled"]
            assert (await lab.local("files.discovery.set",{"enabled":True}))["ok"]
            invite=(await lab.local("invite"))["url"]
            await lab.attach(parse_qs(urlparse(invite).query)["key"][0])
            tib=1 << 40
            assert (await lab.local("files.status"))["maxTransferBytes"]==tib
            large=Path(directory)/"size-boundary.bin"
            with large.open("wb") as sparse:sparse.truncate(tib+1)
            assert not (await lab.local("files.send",{"paths":[str(large)]}))["ok"]
            with large.open("r+b") as sparse:sparse.truncate(tib)
            extra=Path(directory)/"one-more-byte.bin";extra.write_bytes(b"X")
            assert not (await lab.local("files.send",{"paths":[str(large),str(extra)]}))["ok"]
            assert (await lab.local("files.send",{"paths":[str(large)]}))["ok"]
            assert (await lab.local("files.status"))["totalBytes"]==tib
            assert (await lab.local("files.cancelSend"))["ok"]
            assert (await lab.local("clipboard.allow",{"enabled":True}))["ok"]
            assert not (await lab.local("clipboard.push"))["ok"]
            assert (await lab.local("clipboard.allow",{"enabled":False}))["ok"]
            path=Path(directory)/"panel-fixture.bin"
            data=bytes(range(256))*2600
            path.write_bytes(data)
            async def until(kind):
                while True:
                    message=json.loads(await asyncio.wait_for(lab.ws.recv(),4))
                    if message["type"]==kind:return message
            async def ack(message,reason="accepted"):
                await lab.ws.send(json.dumps(lan.frame("ack",{"ref":message["id"],"ok":True,"reason":reason})))
            async def send(cursor=None):
                assert (await lab.local("files.send",{"paths":[str(path)]}))["ok"]
                begin=await until("share.begin")
                state=await lab.local("files.status")
                assert state["phase"]=="Sending" and state["fileCount"]==1 and state["totalBytes"]==len(data) and state["canCancel"]
                assert begin["payload"]["version"]==2 and begin["payload"]["files"][0]["hash"]==hashlib.sha256(data).hexdigest()
                await ack(begin,"accepted" if cursor is None else "resume2/"+json.dumps([cursor]))
            await send()
            out=bytearray()
            while len(out)<len(data):
                frame=await until("share.chunk")
                out.extend(base64.b64decode(frame["payload"]["data"]))
                await ack(frame)
                if len(out)==144*1024:
                    async def measured():
                        while True:
                            state=await lab.local("files.status")
                            if state["bitsPerSecond"]>0:
                                assert state["transferredBytes"]==len(out)
                                return
                            await asyncio.sleep(.04)
                    await asyncio.wait_for(measured(),3)
            assert bytes(out)==data
            last=await until("share.endFile");assert last["payload"]["hash"]==hashlib.sha256(data).hexdigest();await ack(last)
            commit=await until("share.commit");assert not (await lab.local("files.cancelSend"))["ok"];await ack(commit)
            for _ in range(30):
                state=await lab.local("files.status")
                if state["phase"]=="Sent":break
                await asyncio.sleep(.03)
            assert state["phase"]=="Sent" and state["bytes"]==len(data) and state["bitsPerSecond"]==0
            await send()
            pending=await until("share.chunk")
            assert (await lab.local("files.cancelSend"))["ok"]
            abort=await until("share.abort");assert abort["payload"]["id"]==pending["payload"]["id"]
            await ack(pending)
            assert (await lab.local("files.status"))["phase"]=="Cancelled"
            for offset,skip in ((234567,False),(len(data),True)):
                await send({"offset":offset,"skip":skip})
                n=offset
                while n<len(data):
                    m=await until("share.chunk");assert m["payload"]["offset"]==n
                    block=base64.b64decode(m["payload"]["data"]);assert block==data[n:n+len(block)];n+=len(block);await ack(m)
                end=await until("share.endFile");assert end["payload"]["hash"]==hashlib.sha256(data).hexdigest();await ack(end)
                await ack(await until("share.commit"))
                for _ in range(50):
                    if (await lab.local("files.status"))["phase"]=="Sent":break
                    await asyncio.sleep(.02)
                assert (await lab.local("files.status"))["bytes"]==len(data)
            await lab.ws.close()
            print("Passed offline controls, recipient permissions, transfer rate, cancellation and confirmed delivery.")
        finally:
            await lab.stop()
            lab.log.close()


if __name__=="__main__":
    asyncio.run(run())
