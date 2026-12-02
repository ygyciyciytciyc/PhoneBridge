"""Authenticated LAN peer and same-user Unix socket for the CachyOS phone widget."""
import argparse
import asyncio
import contextlib
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import ssl
import time
from urllib.parse import urlencode
import uuid

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed
from store import Store, b64
from hfp import HandsFree, STATES, BOUND_STREAM, output

MAX_BLOB=12*1024*1024
FAIL_STATUS={"awake":False,"unlocked":False,"input":False,"output":False,"notifications":False,"hfp":False,"btAddress":"","capabilities":[]}
def envelope(kind,payload=None,ack=False):
    return {"v":1,"id":str(uuid.uuid4()),"ts":int(time.time()*1000),"type":kind,"payload":payload or {},"ack":ack}

def parse(raw):
    if not isinstance(raw,str) or len(raw)>512000: raise ValueError("Invalid envelope")
    f=json.loads(raw)
    if f.get("v")!=1 or not isinstance(f.get("payload"),dict) or not re.fullmatch(r"[a-z][a-zA-Z.]{1,63}",f["type"]): raise ValueError("Invalid envelope")
    if str(uuid.UUID(f["id"]))!=f["id"] or abs(time.time()*1000-f["ts"])>30000: raise ValueError("Stale envelope")
    return f

def runtime_path():
    root=Path(os.environ.get("XDG_RUNTIME_DIR",f"/run/user/{os.getuid()}"))/"phonebridge"
    root.mkdir(mode=0o700,parents=True,exist_ok=True)
    return root/"control.sock"

async def send(ws,kind,p=None,ack=False):
    f=envelope(kind,p,ack); await ws.send(json.dumps(f,separators=(",",":"))); return f["id"]

class Bridge:
    def __init__(self,store,port,host):
        self.store,self.port,self.host=store,port,host
        self.ws=None; self.pub=""; self.watchers=set(); self.pending={}; self.present={}
        self.calls={}; self.notices={}; self.status={}; self.caps={}; self.hfp=HandsFree()
        self.desktop=dict(FAIL_STATUS); self.offer=None; self.last_rx=0; self.seen={}
        self.lock=asyncio.Lock(); self.remote_lock=asyncio.Lock(); self.hfp_events={}; self.avahi=None
        self.revision=0
        self.heartbeat_seen=False; self.last_dial=None; self.playback=None

    def snapshot(self):
        return {"connected":self.ws is not None,"status":self.status,"capabilities":self.caps,"desktop":self.desktop,
                "calls":list(self.calls.values()),"notifications":list(self.notices.values()),"revision":self.revision}
    async def publish(self,event,data=None):
        msg=(json.dumps({"event":event,"data":data if data is not None else self.snapshot()},separators=(",",":"))+"\n").encode()
        for w in list(self.watchers):
            try:
                if w.transport.get_write_buffer_size()>512000: raise ConnectionError
                w.write(msg); await asyncio.wait_for(w.drain(),.2)
            except (OSError,ConnectionError,TimeoutError): self.watchers.discard(w);w.close()

    async def request(self,kind,payload,timeout=6):
        ws=self.ws
        if not ws: return False
        f=envelope(kind,payload,True); future=asyncio.get_running_loop().create_future()
        self.pending[f["id"]]=future
        try:
            await ws.send(json.dumps(f)); return await asyncio.wait_for(future,timeout)
        except (ConnectionClosed,TimeoutError): return False
        finally: self.pending.pop(f["id"],None)

    async def ack(self,ws,f,ok,reason=""):
        await send(ws,"ack",{"ref":f["id"],"ok":ok,"reason":reason or ("accepted" if ok else "unavailable")})

    async def present_call(self,ws,f):
        cid=f["payload"].get("callId"); future=asyncio.get_running_loop().create_future()
        if cid not in self.calls or not self.watchers:
            await self.ack(ws,f,False);return
        self.present[cid]=future
        try:
            await self.publish("present",{"id":cid})
            ok=await asyncio.wait_for(future,.17)
        except TimeoutError: ok=False
        finally: self.present.pop(cid,None)
        if self.ws is ws: await self.ack(ws,f,ok)

    async def handler(self,ws):
        address=ipaddress.ip_address(ws.remote_address[0])
        if not (address.is_private or address.is_link_local) or ws.request.path!="/bridge" or ws.request.headers.get("Origin"):
            await ws.close(1008,"Native client required"); return
        nonce=b64(secrets.token_bytes(32)); tasks=set()
        try:
            await send(ws,"auth.challenge",{"desktop":self.store.get("id"),"challenge":nonce})
            frame=parse(await asyncio.wait_for(ws.recv(),6))
            if frame["type"]!="auth.proof": raise ValueError("Proof required")
            pub=self.store.authenticate(frame["payload"],nonce)
            async with self.lock:
                if self.ws is not None:
                    # Do not let a second phone silently take ownership of an active session.
                    await ws.close(1013,"Desktop in use"); return
                self.ws,self.pub=ws,pub; self.seen.clear(); self.offer=None; self.last_rx=time.monotonic(); self.heartbeat_seen=False
                self.store.set("lastPhone",pub)
            await send(ws,"auth.ok",{"desktop":self.store.get("id")})
            await self.publish("state"); self.hfp.changed.set()
            async for raw in ws:
                if self.ws is not ws: break
                if isinstance(raw,bytes):
                    self.store.asset(pub,self.offer,raw); self.offer=None;continue
                f=parse(raw); k,p=f["type"],f["payload"]
                if k=="ack":
                    future=self.pending.get(p.get("ref"))
                    if future and not future.done():future.set_result(p.get("ok") is True)
                    continue
                if f["id"] in self.seen:
                    if f.get("ack"): await self.ack(ws,f,self.seen[f["id"]][1])
                    continue
                now=time.monotonic()
                self.seen={i:v for i,v in self.seen.items() if now-v[0]<65}
                if len(self.seen)>8000: raise ValueError("Message rate exceeded")
                self.seen[f["id"]]=(now,False)
                if k=="call.present":
                    task=asyncio.create_task(self.present_call(ws,f));tasks.add(task);task.add_done_callback(tasks.discard);continue
                ok=await self.receive(pub,k,p)
                self.seen[f["id"]]=(now,ok)
                if f.get("ack"): await self.ack(ws,f,ok)
                if k=="device.revoke":await ws.close(1000,"Access revoked");break
        except (Exception,ConnectionClosed):
            with contextlib.suppress(Exception): await ws.close(1008,"Session ended")
        finally:
            for t in tasks:t.cancel()
            if ws is self.ws:
                self.ws=None; self.pub=""; self.store.reset(); self.offer=None
                for f in list(self.pending.values())+list(self.present.values()):
                    if not f.done(): f.set_result(False)
                self.pending.clear();self.present.clear()
                await self.stop_playback()
                own_audio=self.hfp.audio_owned; await self.hfp.stop_audio()
                if own_audio and self.hfp.gateway:
                    with contextlib.suppress(Exception): await self.hfp.profile(False)
                self.calls.clear();self.notices.clear();self.status={};self.caps={};self.hfp_events.clear()
                self.desktop=dict(FAIL_STATUS)
                await self.publish("state")

    async def receive(self,pub,k,p):
        if k=="device.heartbeat":
            self.last_rx=time.monotonic(); self.heartbeat_seen=True
            await send(self.ws,"desktop.heartbeat",{"echo":p.get("ping")})
        elif k=="device.connected":
            label=str(p.get("name","Android phone"))[:80]
            with self.store.db: self.store.db.execute("UPDATE phone SET label=? WHERE pub=?",(label,pub))
        elif k=="device.revoke":
            self.store.revoke(pub);return True
        elif k in ("device.status","device.capabilities"):
            if k.endswith("status"): self.status=p
            else: self.caps=p
            await self.publish("state")
        elif k=="call.snapshot":
            self.calls={s["id"]:s for s in p["rows"] if s.get("state")!="DISCONNECTED"}
            await self.publish("state")
        elif k in ("call.incoming","call.outgoing","call.updated","call.connected","call.holding","call.ended"):
            cid=p.get("id")
            if not isinstance(cid,str): return False
            if k=="call.ended":
                self.calls.pop(cid,None); await self.publish("video",{"id":cid})
            else:
                self.calls[cid]=p
                if k=="call.incoming":await self.stop_playback()
            await self.publish("state")
        elif k in ("call.video.frame","call.video.stopped"):
            cid=p.get("callId"); call=self.calls.get(cid)
            if not call or call.get("provider")!="cellular" or not self.caps.get("video"):return False
            if k=="call.video.frame":
                jpeg=p.get("jpeg","")
                if call.get("videoState")!="video" or not isinstance(jpeg,str) or len(jpeg)>128000 or not jpeg.startswith("/9j/") or not re.fullmatch(r"[A-Za-z0-9+/]+=*",jpeg):return False
                await self.publish("video",{"id":cid,"jpeg":jpeg})
            else:await self.publish("video",{"id":cid})
        elif k=="notification.reset":
            self.notices.clear();await self.publish("notices",[])
        elif k in ("notification.posted","notification.updated","notification.removed"):
            if k=="notification.removed": self.notices.pop(p["id"],None)
            else:
                self.notices[p["id"]]=p
                if len(self.notices)>128: self.notices.pop(next(iter(self.notices)))
            await self.publish("notices",list(self.notices.values()))
        elif k in ("blob.offer","ringtone.file"):
            self.offer=None
            if not re.fullmatch(r"[A-Za-z0-9_-]{43}",p["hash"]) or not 0<p["size"]<=MAX_BLOB or p["kind"] not in ("ringtone","contact-photo"): return False
            if self.store.has_blob(pub,p["hash"]): return False
            self.offer=p
        elif k in ("blob.commit","blob.check"): return bool(re.fullmatch(r"[A-Za-z0-9_-]{43}",p["hash"])) and self.store.has_blob(pub,p["hash"])
        elif k in ("contacts.snapshot","contacts.updated","contacts.deleted","history.snapshot","history.updated","ringtone.metadata","ringtone.changed"):
            kind=k.split(".")[0];self.store.sync(pub,kind,p)
            if p.get("stage")=="commit":
                self.revision+=1; await self.publish("catalog",{"kind":kind})
        elif k in ("permissions.changed","device.accessibility","call.audio.changed","call.video.changed","call.video.requested","sync.error"):
            await self.publish(k,p)
        else: return False
        return True

    async def monitor(self):
        while True:
            ws=self.ws
            if ws:
                if time.monotonic()-self.last_rx>16: await ws.close(1001,"Heartbeat expired"); continue
                try:
                    row=self.store.db.execute("SELECT bt FROM phone WHERE pub=?",(self.pub,)).fetchone()
                    await self.hfp.refresh(row[0] if row else "")
                    state=await self.hfp.status(bool(self.watchers))
                except Exception: state=dict(FAIL_STATUS)
                if ws is self.ws:
                    # A reconnect must receive a current readiness snapshot.
                    changed=state!=self.desktop
                    self.desktop=state
                    if changed:await self.publish("state")
                    with contextlib.suppress(ConnectionClosed):
                        await send(ws,"desktop.status",state)
                        active={path:props.copy() for path,props in self.hfp.calls.items()} if state["hfp"] and self.status.get("hfp") else {}
                        for path,props in active.items():
                            if self.hfp_events.get(path)!=props:
                                raw=props.get("State",""); direction="incoming" if raw in ("incoming","waiting") else "outgoing" if raw in ("dialing","alerting") else "unknown"
                                await send(ws,"desktop.hfp",{"ref":path,"state":STATES.get(raw,"CONNECTING"),
                                    "number":props.get("LineIdentification") or props.get("IncomingLine"),"name":props.get("Name"),"direction":direction})
                        for path in self.hfp_events.keys()-active.keys():
                            await send(ws,"desktop.hfp",{"ref":path,"state":"DISCONNECTED","routeLost":not state["hfp"]})
                        self.hfp_events=active
            self.hfp.changed.clear()
            try: await asyncio.wait_for(self.hfp.changed.wait(),4 if ws else 30)
            except TimeoutError: pass

    def directory(self):
        if not self.pub:return {"contacts":[],"history":[],"ringtones":[],"mailbox":self.store.mailbox(self.mailbox_owner())}
        return {"mailbox":self.store.mailbox(self.pub),**{key:self.store.rows(self.pub,kind) for key,kind in [("contacts","contacts"),("history","history"),("ringtones","ringtone")]}}

    async def stop_playback(self):
        if self.playback and self.playback.returncode is None:
            with contextlib.suppress(ProcessLookupError):self.playback.terminate()
            await self.playback.wait()
        self.playback=None

    def mailbox_owner(self):
        key=self.pub or self.store.get("lastPhone")
        return key if self.store.db.execute("SELECT 1 FROM phone WHERE pub=?",(key,)).fetchone() else ""

    async def play_voicemail(self,filename):
        if self.calls or not any(row["id"]==filename for row in self.store.mailbox(self.mailbox_owner())):return False
        await self.stop_playback()
        nodes=await self.hfp.endpoints()
        if not nodes["speaker"]:return False
        path=self.store.home/"voicemail"/filename
        if not path.is_file():return False
        self.playback=await asyncio.create_subprocess_exec("pw-play","--properties",BOUND_STREAM,"--target",nodes["speaker"],str(path),stderr=asyncio.subprocess.DEVNULL)
        return True

    async def action(self,op,p):
        if not self.ws: return False
        if op in ("contacts.sync","history.sync","ringtone.sync","device.status.request","notification.action","notification.dismiss","notification.reply"):
            return await self.request(op,p)
        if not op.startswith("call."):return False
        async with self.remote_lock:
            cid=p.get("callId"); call=self.calls.get(cid); action=op[5:]
            if action=="dial":
                # Never attempt a second transport after an ambiguous acknowledgement.
                target=(self.pub,p.get("number"),p.get("simId"),bool(p.get("video")))
                now=time.monotonic()
                if self.last_dial and self.last_dial[0]==target and now-self.last_dial[1]<5: return False
                self.last_dial=(target,now)
                if self.desktop["hfp"] and not p.get("video") and not p.get("simId"):
                    if not await self.request("call.validateDial",p): return False
                    await self.hfp.action("dial",None,p); return True
                return await self.request(op,p)
            if not call or call.get("protected"): return False
            ref=call.get("hfpRef")
            if action=="transfer.desktop" and not self.desktop["hfp"] and self.hfp.device:
                if not await self.request("call.validateTransfer",{"callId":cid}):return False
                await self.hfp.profile(True);asyncio.create_task(self.recover_audio(cid,self.ws));return True
            if ref and self.desktop["hfp"] and not p.get("receiveVideo") and action in ("answer","reject","hangup","hold","resume","dtmf","conference","mute","transfer.phone","transfer.desktop","voicemail","takeover"):
                if not await self.request("call.validateControl",{"callId":cid,"operation":action}) or cid not in self.calls: return False
                if action=="voicemail":
                    if not await self.request("call.voicemail.prepare",{"callId":cid,"automatic":p.get("automatic") is True}):return False
                    pub=self.pub
                    async def saved(filename,seconds):
                        self.store.record_voicemail(pub,call,filename,seconds)
                        if self.pub==pub: await self.publish("catalog",{"kind":"mailbox"})
                    await self.hfp.voicemail(ref,p,self.store.home/"voicemail",saved);return True
                if action=="takeover":
                    await self.hfp.stop_audio(); await self.hfp.pipes();return True
                await self.hfp.action(action,ref,p)
                self.hfp.changed.set()
                if action=="answer":
                    self.hfp.audio_owned=True
                    asyncio.create_task(self.attach_on_active(ref))
                return True
            return await self.request(op,p)

    async def recover_audio(self,cid,ws):
        for _ in range(24):
            call=self.calls.get(cid)
            if self.ws is not ws or not call or call.get("state")!="ACTIVE":return
            ref=call.get("hfpRef")
            if ref and ref in self.hfp.calls and self.desktop["hfp"] and not call.get("protected"):
                with contextlib.suppress(RuntimeError,OSError):await self.hfp.action("transfer.desktop",ref,{})
                return
            await asyncio.sleep(.35)

    async def attach_on_active(self,ref):
        for _ in range(25):
            if not self.ws or ref not in self.hfp.calls or self.hfp.mail or not self.hfp.audio_owned:return
            if self.hfp.calls[ref]["State"]=="active":
                try: await self.hfp.pipes();return
                except (RuntimeError,OSError):pass
            await asyncio.sleep(.2)

    async def local(self,reader,writer):
        try:
            data=json.loads(await asyncio.wait_for(reader.readline(),4)); method=data.get("op"); p=data.get("payload",{})
            async def answer(value):
                writer.write((json.dumps(value,separators=(",",":"))+"\n").encode());await writer.drain()
            if method=="subscribe":
                self.watchers.add(writer);self.hfp.changed.set();await answer({"event":"state","data":self.snapshot()})
                await reader.read()
            elif method=="presented":
                f=self.present.get(p.get("callId"))
                if f and not f.done():f.set_result(True)
                await answer({"ok":f is not None})
            elif method=="status":
                await answer({"connected":self.ws is not None,"trusted":self.store.db.execute("SELECT COUNT(*) FROM phone").fetchone()[0],
                    "widget":bool(self.watchers),"hfp":self.desktop["hfp"],"phone":self.status.get("model"),"route":self.status.get("route"),
                    "desktopAdapter":bool(self.hfp.adapter),"network":self.status.get("network"),"latencyMs":self.status.get("latencyMs"),
                    "heartbeatAgeMs":round(1000*(time.monotonic()-self.last_rx)) if self.ws and self.heartbeat_seen else None})
            elif method=="directory": await answer(self.directory())
            elif method=="mailbox.play":await answer({"ok":await self.play_voicemail(p.get("id"))})
            elif method=="mailbox.stop":await self.stop_playback();await answer({"ok":True})
            elif method=="notices": await answer({"notifications":list(self.notices.values())})
            elif method=="invite":
                token=self.store.invitation()
                await answer({"url":"phonebridge://pair?"+urlencode({"v":1,"id":self.store.get("id"),"name":"CachyOS","host":self.host or await lan_ip(),
                    "port":self.port,"pin":self.store.pin,"key":token})})
            elif method=="bind":
                addr=str(p.get("address","")).upper()
                if not self.pub or not re.fullmatch(r"([0-9A-F]{2}:){5}[0-9A-F]{2}",addr): raise ValueError
                with self.store.db:self.store.db.execute("UPDATE phone SET bt=? WHERE pub=?",(addr,self.pub))
                self.hfp.changed.set();await answer({"ok":True})
            elif method=="revoke":
                pub=self.pub
                if not pub:
                    rows=self.store.db.execute("SELECT pub FROM phone").fetchall()
                    if len(rows)!=1: raise ValueError("Choose a phone")
                    pub=rows[0][0]
                self.store.revoke(pub)
                if self.ws: await send(self.ws,"desktop.revoke",{}); await self.ws.close()
                await answer({"ok":True})
            elif method=="action": await answer({"ok":await self.action(data.get("type",""),p)})
            else:await answer({"ok":False})
        except (Exception,asyncio.CancelledError):
            if not writer.is_closing():
                with contextlib.suppress(Exception):writer.write(b'{"ok":false,"reason":"unavailable"}\n');await writer.drain()
        finally:
            self.watchers.discard(writer);self.hfp.changed.set();writer.close()

async def lan_ip():
    routes=json.loads(await output("ip","-j","route","get","192.0.2.1") or "[]")
    choices=[r.get("prefsrc") for r in routes if r.get("prefsrc")]
    interfaces=json.loads(await output("ip","-j","-4","address","show","up") or "[]")
    choices += [a["local"] for i in interfaces if not i["ifname"].startswith(("lo","docker","br-","veth","tun","wg"))
                for a in i.get("addr_info",[]) if a.get("scope")=="global"]
    for s in choices:
        addr=ipaddress.ip_address(s)
        if addr.is_private and not addr.is_loopback and not addr.is_unspecified:return s
    raise RuntimeError("No LAN address for invitation")

async def main():
    parser=argparse.ArgumentParser();parser.add_argument("--port",type=int,default=41846);parser.add_argument("--host")
    args=parser.parse_args();os.umask(0o077)
    home=Path(os.environ.get("XDG_STATE_HOME",Path.home()/".local/state"))/"phonebridge"
    store=Store(home)
    bridge=Bridge(store,args.port,args.host)
    with contextlib.suppress(Exception):await bridge.hfp.open()
    ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);ctx.minimum_version=ssl.TLSVersion.TLSv1_3
    ctx.load_cert_chain(store.cert,store.key)
    path=runtime_path();path.unlink(missing_ok=True)
    local=await asyncio.start_unix_server(bridge.local,path=str(path),limit=64000)
    os.chmod(path,0o600)
    stop=asyncio.Event();loop=asyncio.get_running_loop()
    for sig in (signal.SIGTERM,signal.SIGINT):loop.add_signal_handler(sig,stop.set)
    task=asyncio.create_task(bridge.monitor())
    try:
        async with serve(bridge.handler,"0.0.0.0",args.port,ssl=ctx,compression=None,max_size=MAX_BLOB+35,ping_interval=10,ping_timeout=12,open_timeout=6):
            bridge.avahi=await asyncio.create_subprocess_exec("avahi-publish-service","PhoneBridge · CachyOS","_phonebridge._tcp",str(args.port),"id="+store.get("id"),"v=1",stdout=asyncio.subprocess.DEVNULL,stderr=asyncio.subprocess.DEVNULL)
            await stop.wait()
    finally:
        task.cancel()
        if bridge.avahi and bridge.avahi.returncode is None:bridge.avahi.terminate();await bridge.avahi.wait()
        local.close();await local.wait_closed();path.unlink(missing_ok=True)
        await bridge.hfp.stop_audio()

if __name__=="__main__":asyncio.run(main())
