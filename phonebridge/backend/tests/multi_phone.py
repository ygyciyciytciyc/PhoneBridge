"""Exercise two concurrent signed clients, with a real socket and independent journals."""
import asyncio
import json
import tempfile
import uuid
from urllib.parse import parse_qs, urlparse

from cryptography.hazmat.primitives.asymmetric import ec
from lan import Lab, frame


async def receive(socket, kind, predicate=lambda p: True):
    async with asyncio.timeout(4):
        while True:
            msg = json.loads(await socket.recv())
            if msg["type"] == kind and predicate(msg["payload"]):
                return msg


async def packet(socket, kind, payload):
    msg = frame(kind, payload, True)
    await socket.send(json.dumps(msg))
    reply = await receive(socket, "ack", lambda p: p["ref"] == msg["id"])
    assert reply["payload"]["ok"], reply


async def approve(socket, msg):
    await socket.send(json.dumps(frame("ack", {"ref":msg["id"],"ok":True})))


async def run():
    with tempfile.TemporaryDirectory() as path:
        lab = Lab(path)
        await lab.start()
        other = ec.generate_private_key(ec.SECP256R1())
        async def join(key):
            invite = (await lab.local("invite"))["url"]
            return await lab.attach(parse_qs(urlparse(invite).query)["key"][0], key)
        async def roster():
            return {r["label"]:r for r in (await lab.local("device.list"))["devices"]}
        try:
            a,b = await join(lab.key),await join(other)
            for ws,name,battery,sim in [(a,"Alpha",18,3),(b,"Beta",85,5)]:
                await packet(ws,"device.connected",{"name":name})
                lines=[{"id":sim,"slot":0,"carrier":name}]
                if ws is b:
                    lines.append({"id":3,"slot":1,"carrier":"Beta secondary"})
                await packet(ws,"device.status",{"model":name,"network":"wifi","battery":battery,"charging":ws==b,
                    "desktopMode":True,"sim":lines})
                await packet(ws,"device.heartbeat",{"ping":battery})
            rows=await roster()
            aa,bb=rows["Alpha"]["id"],rows["Beta"]["id"]
            assert all(d["connected"] for d in rows.values())
            assert rows["Alpha"]["battery"]==18 and rows["Beta"]["charging"] and rows["Alpha"]["selected"]
            assert [line["id"] for line in rows["Beta"]["sim"]]==[5,3]
            await lab.attach(key=other,success=False)
            await lab.attach(key=ec.generate_private_key(ec.SECP256R1()),success=False)
            await lab.local("calls.arm",{"enabled":True})
            dial_id=str(uuid.uuid4())
            for cmd,device,sim,socket in (("call.dial",bb,"5",b),("call.validateDial",bb,"3",b),("call.validateDial",aa,"3",a)):
                task=asyncio.create_task(lab.local(cmd,{"number":"+12025550123","simId":sim,"deviceId":device},id=dial_id if cmd=="call.dial" else str(uuid.uuid4())))
                message=await receive(socket,cmd)
                assert message["payload"]=={"number":"+12025550123","simId":sim}
                await approve(a if socket is b else b,message)
                await asyncio.sleep(.05)
                assert not task.done()
                await approve(socket,message)
                assert (await task)["ok"]
            changed=await lab.local("call.dial",{"number":"+12025550123","simId":"3","deviceId":aa},id=dial_id)
            assert changed["reason"]=="command-id-used-for-different-call"
            assert not (await lab.local("call.dial",{"number":"1234","deviceId":aa,"simId":"5"}))["ok"]
            for ws in (a,b): await packet(ws,"notification.posted",{"id":"same","title":"Generated"})
            notices=(await lab.local("notification.list"))["notifications"]
            assert len({n["id"] for n in notices})==2
            target=next(n["id"] for n in notices if n["deviceId"]==bb)
            task=asyncio.create_task(lab.local("notification.dismiss",{"id":target}))
            message=await receive(b,"notification.dismiss")
            assert message["payload"]["id"]=="same"
            await approve(b,message);assert (await task)["ok"]
            assert (await lab.local("device.policy",{"id":bb,"notifications":False,"audio":False}))["ok"]
            reply=await receive(b,"desktop.status",lambda p: p.get("mirrorNotifications") is False)
            assert not any(reply["payload"][k] for k in ("hfp","input","output","canConverse"))
            await packet(b,"notification.posted",{"id":"muted"})
            assert [n["deviceId"] for n in (await lab.local("notification.list"))["notifications"]]==[aa]
            transactions={name:str(uuid.uuid4()) for name in ("Alpha","Beta")}
            for ws,name in [(a,"Alpha"),(b,"Beta")]:
                await packet(ws,"contacts.snapshot",{"stage":"begin","full":True,"tx":transactions[name]})
                await packet(ws,"contacts.snapshot",{"stage":"rows","tx":transactions[name],"rows":[{"id":"1","name":name}]})
            for ws,name in [(a,"Alpha"),(b,"Beta")]: await packet(ws,"contacts.snapshot",{"stage":"commit","tx":transactions[name]})
            assert (await lab.local("directory"))["contacts"][0]["name"]=="Alpha"
            assert (await lab.local("device.select",{"id":bb}))["ok"]
            assert (await lab.local("directory"))["contacts"][0]["name"]=="Beta"
            assert (await roster())["Alpha"]["connected"]
            assert (await lab.local("device.disconnect",{"id":aa}))["ok"]
            await asyncio.wait_for(a.wait_closed(),3)
            await lab.attach(key=lab.key,success=False)
            assert (await roster())["Beta"]["connected"]
            assert not (await lab.local("call.dial",{"number":"1234","deviceId":aa}))["ok"]
            assert (await lab.local("device.connect",{"id":aa}))["ok"]
            a=await lab.attach(key=lab.key)
            await b.close()
            assert (await roster())["Alpha"]["selected"]
            await a.close()
            await lab.stop();await lab.start()
            rows=await roster()
            assert rows["Beta"]["policy"]=={"notifications":False,"audio":False}
            a,b=await lab.attach(key=lab.key),await lab.attach(key=other)
            assert (await lab.local("device.forget",{"id":bb}))["ok"]
            await b.wait_closed()
            assert set(await roster())=={"Alpha"}
            await packet(a,"device.heartbeat",{"ping":1})
            await a.close()
            print("Two concurrent identities, targeted SIMs, acknowledgments, notification and audio policies, directory isolation, reconnect, restart and revoke passed.")
        finally:
            await lab.stop()


if __name__=="__main__":
    asyncio.run(run())
