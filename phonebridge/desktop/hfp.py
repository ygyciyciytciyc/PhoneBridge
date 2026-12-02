"""Operate only the selected Bluetooth phone through PipeWire and BlueZ."""
import asyncio
import contextlib
import json
import os
import re
import shutil
import time
from pathlib import Path
from dbus_next import BusType, Message, MessageType, Variant
from dbus_next.aio import MessageBus

PW="org.pipewire.Telephony"
ROOT="/org/pipewire/Telephony"
AG=PW+".AudioGateway1"
TRANSPORT=PW+".AudioGatewayTransport1"
CALL=PW+".Call1"
PROPS="org.freedesktop.DBus.Properties"
OM="org.freedesktop.DBus.ObjectManager"
STATES={"active":"ACTIVE","held":"HOLDING","dialing":"DIALING","alerting":"RINGING","incoming":"INCOMING","waiting":"INCOMING","disconnected":"DISCONNECTED"}
BOUND_STREAM='{"node.dont-fallback":true,"node.dont-reconnect":true}'


async def output(*args):
    p=await asyncio.create_subprocess_exec(*args,stdout=asyncio.subprocess.PIPE,stderr=asyncio.subprocess.DEVNULL)
    try:
        data,_=await asyncio.wait_for(p.communicate(),2)
        return data.decode().strip() if p.returncode==0 else ""
    except (TimeoutError,asyncio.CancelledError):
        if p.returncode is None: p.kill()
        await p.wait()
        raise


async def dbcall(bus,dest,path,iface,method,sig="",args=None):
    if bus is None: raise RuntimeError("Bus unavailable")
    reply=await asyncio.wait_for(bus.call(Message(destination=dest,path=path,interface=iface,member=method,signature=sig,body=args or [])),2)
    if reply.message_type==MessageType.ERROR: raise RuntimeError("Operation unavailable")
    return reply.body


def plain(obj):
    return {k:v.value for k,v in obj.items()}


class HandsFree:
    def __init__(self):
        self.session=self.system=None
        self.address=self.adapter=self.gateway=""
        self.device=None
        self.transports={}
        self.calls={}
        self.nodes={}
        self.loops={}
        self.mail=None
        self.mail_ref=None
        self.audio_owned=False
        self.changed=asyncio.Event()
        self.session_id=""
        self.sleep=False

    async def open(self):
        self.session=await MessageBus().connect()
        self.system=await MessageBus(bus_type=BusType.SYSTEM).connect()
        for bus,sender in [(self.session,PW),(self.system,"org.bluez"),(self.system,"org.freedesktop.login1")]:
            await dbcall(bus,"org.freedesktop.DBus","/org/freedesktop/DBus","org.freedesktop.DBus","AddMatch","s",[f"type='signal',sender='{sender}'"])
        def signal(msg):
            if msg.message_type!=MessageType.SIGNAL: return
            if msg.interface=="org.freedesktop.login1.Manager" and msg.member=="PrepareForSleep": self.sleep=bool(msg.body[0])
            self.changed.set()
        self.session.add_message_handler(signal);self.system.add_message_handler(signal)
        self.session_id=await output("loginctl","show-user",str(os.getuid()),"-p","Display","--value")

    async def refresh(self,address):
        if self.address!=address:
            await self.stop_audio()
        self.address=address
        objects=(await dbcall(self.session,PW,ROOT,OM,"GetManagedObjects"))[0]
        self.gateway=next((path for path,v in objects.items() if AG in v and address and plain(v[AG]).get("Address","").upper()==address.upper()),"")
        self.transports=plain(objects.get(self.gateway,{}).get(TRANSPORT,{}))
        self.calls={path:plain(v[CALL]) for path,v in objects.items() if self.gateway and path.startswith(self.gateway+"/") and CALL in v}
        blue=(await dbcall(self.system,"org.bluez","/",OM,"GetManagedObjects"))[0]
        target=next((path for path,v in blue.items() if "org.bluez.Device1" in v and address and plain(v["org.bluez.Device1"]).get("Address")==address),None)
        self.device=target
        adapters=[(path,plain(v["org.bluez.Adapter1"])) for path,v in blue.items() if "org.bluez.Adapter1" in v and plain(v["org.bluez.Adapter1"]).get("Powered")]
        self.adapter=next((v.get("Address","") for path,v in adapters if target and target.startswith(path+"/")),adapters[0][1].get("Address","") if len(adapters)==1 else "")
        if self.mail_ref and self.mail_ref not in self.calls:
            await self.stop_audio()
        elif self.audio_owned and not self.calls:
            await self.stop_audio()

    async def endpoints(self):
        async def scan(plural):
            try: rows=json.loads(await output("pactl","-f","json","list",plural) or "[]")
            except (ValueError,OSError,TimeoutError): return "", ""
            default=await output("pactl","get-default-"+("source" if plural=="sources" else "sink"))
            local=[]; remote=[]
            for row in rows:
                name=row.get("name",""); props=row.get("properties",{})
                if not name or name.endswith(".monitor"): continue
                addr=str(props.get("api.bluez5.address","")).upper()
                same=bool(self.address) and (addr==self.address or self.address.replace(":","_") in name.upper())
                if same:
                    profile=str(props.get("api.bluez5.profile",""))+" "+name
                    if not any(x in profile.lower() for x in ("a2dp","bap")): remote.append(name)
                elif name==default or props.get("device.api") in ("alsa","bluez5"): local.append(name)
            return (default if default in local else local[0] if len(local)==1 else ""), (remote[0] if len(remote)==1 else "")
        (mic,rx),(speaker,tx)=await asyncio.gather(scan("sources"),scan("sinks"))
        self.nodes={"mic":mic,"speaker":speaker,"rx":rx,"tx":tx}
        return self.nodes

    async def status(self,has_ui):
        active=await output("loginctl","show-session",self.session_id,"-p","Active","-p","LockedHint") if self.session_id else ""
        lock=await output("hyprctl","-j","locked") if shutil.which("hyprctl") else ""
        try: unlocked=json.loads(lock)["locked"] is False
        except (ValueError,TypeError,KeyError): unlocked=False
        n=await self.endpoints()
        capabilities=[]
        if self.gateway:
            capabilities=["dial","answer","reject","hangup","dtmf","transfer.phone","transfer.desktop","hold","resume","conference"]
            if n["mic"] and n["speaker"]: capabilities+=["mute"]
            if n["tx"] and n["rx"] and shutil.which("pw-play") and shutil.which("pw-record"): capabilities+=["voicemail"]
        return {"awake":not self.sleep and "Active=yes" in active,"unlocked":unlocked and "LockedHint=no" in active,
                "notifications":has_ui,"input":bool(n["mic"] and (not self.gateway or n["tx"])),
                "output":bool(n["speaker"] and (not self.gateway or n["rx"])),"hfp":bool(self.gateway),
                "btAddress":self.adapter,"exclusive":False,"capabilities":capabilities,
                "muted":self.audio_owned and not self.mail and "output" in self.loops and "input" not in self.loops}

    async def stop_children(self):
        for p in list(self.loops.values()):
            if p.returncode is None:
                p.terminate()
            with contextlib.suppress(TimeoutError): await asyncio.wait_for(p.wait(),1)
            if p.returncode is None: p.kill(); await p.wait()
        self.loops.clear()

    async def stop_audio(self):
        if self.mail and self.mail is not asyncio.current_task():
            self.mail.cancel()
            with contextlib.suppress(asyncio.CancelledError): await self.mail
        self.mail=None; self.mail_ref=None; self.audio_owned=False
        await self.stop_children()

    async def pipes(self,muted=False):
        await self.stop_children()
        await self.endpoints()
        n=self.nodes
        if not all(n.values()): raise RuntimeError("Duplex nodes unavailable")
        paths=[("output",n["rx"],n["speaker"])]
        if not muted: paths.append(("input",n["mic"],n["tx"]))
        self.audio_owned=True
        for tag,source,sink in paths:
            self.loops[tag]=await asyncio.create_subprocess_exec("pw-loopback","-n","phonebridge-"+tag,"-i",BOUND_STREAM,"-o",BOUND_STREAM,"-C",source,"-P",sink,
                stdout=asyncio.subprocess.DEVNULL,stderr=asyncio.subprocess.DEVNULL)

    async def profile(self,connect):
        if not getattr(self,"device",None): raise RuntimeError("Bound phone unavailable")
        await dbcall(self.system,"org.bluez",self.device,"org.bluez.Device1","ConnectProfile" if connect else "DisconnectProfile","s",["0000111f-0000-1000-8000-00805f9b34fb"])

    async def action(self,op,ref,data):
        if op=="transfer.desktop" and not self.gateway:
            await self.profile(True); return
        if not self.gateway: raise RuntimeError("No matching HFP gateway")
        if op=="dial":
            number=data.get("number","")
            if not re.fullmatch(r"[+]?[0-9]{3,15}",number): raise ValueError("Invalid number")
            await dbcall(self.session,PW,self.gateway,AG,"Dial","s",[number]); return
        if ref not in self.calls: raise ValueError("Stale call")
        state=self.calls[ref].get("State")
        if op in ("answer","reject","hangup"):
            if op!="hangup" and state not in ("incoming","waiting"): raise ValueError("Stale call")
            if op=="answer" and state=="waiting" and any(v.get("State")=="active" for v in self.calls.values()):
                await dbcall(self.session,PW,self.gateway,AG,"HoldAndAnswer");return
            await dbcall(self.session,PW,ref,CALL,"Answer" if op=="answer" else "Hangup"); return
        if op=="dtmf" and state=="active" and re.fullmatch(r"[0-9*#]",data.get("tone","")):
            await dbcall(self.session,PW,self.gateway,AG,"SendTones","s",[data["tone"]]); return
        if op in ("hold","resume"):
            if (op=="hold" and state!="active") or (op=="resume" and state!="held"): raise ValueError("Stale call")
            await dbcall(self.session,PW,self.gateway,AG,"SwapCalls"); return
        if op=="conference" and len(self.calls)>=2:
            await dbcall(self.session,PW,self.gateway,AG,"CreateMultiparty"); return
        if op=="transfer.phone":
            await self.stop_audio(); await self.profile(False); return
        if op=="transfer.desktop":
            await self.stop_audio()
            if self.transports.get("State")!="active": await dbcall(self.session,PW,self.gateway,TRANSPORT,"Activate")
            await self.pipes(); return
        if op=="mute" and state=="active" and self.audio_owned and not self.mail:
            await self.pipes(data.get("muted") is True); return
        raise RuntimeError("Unavailable for this call")

    def greeting(self,asset):
        base=Path(os.environ.get("XDG_CONFIG_HOME",Path.home()/".config"))/"quickshell/CallApp/sounds"
        if asset in {"preset:"+s for s in ("generic","friends","family","business","busy")}:
            return base/("voicemail-"+asset[7:]+".ogg")
        if re.fullmatch("[a-f0-9]{32}",asset):
            return Path(os.environ.get("XDG_DATA_HOME",Path.home()/".local/share"))/"quickshell/voicemail"/(asset+".ogg")
        raise ValueError("Unknown desktop greeting")

    async def voicemail(self,ref,options,maildir,saved):
        path=self.greeting(options.get("asset",""))
        if self.mail or not path.is_file() or ref not in self.calls: raise ValueError("Voicemail unavailable")
        await self.endpoints()
        if not all(self.nodes[k] for k in ("rx","tx")): raise RuntimeError("Phone audio endpoints unavailable")
        await self.action("answer",ref,{})
        self.mail_ref=ref; self.audio_owned=True
        async def work():
            child=None; name=None; started=0
            try:
                for _ in range(24):
                    if ref not in self.calls: return
                    if self.calls[ref]["State"]=="active": break
                    await asyncio.sleep(.2)
                if self.calls[ref].get("State")!="active": raise RuntimeError("Call did not connect")
                await self.stop_children()
                for sound in [path]+([self.greeting("preset:generic").parent/"beep.ogg"] if options.get("beep") is True else []):
                    child=await asyncio.create_subprocess_exec("pw-play","--properties",BOUND_STREAM,"--target",self.nodes["tx"],str(sound),stderr=asyncio.subprocess.DEVNULL)
                    if await child.wait()!=0: raise RuntimeError("Greeting was not delivered")
                maildir.mkdir(mode=0o700,parents=True,exist_ok=True)
                name=maildir/(str(time.time_ns())+".wav")
                child=await asyncio.create_subprocess_exec("pw-record","--properties",BOUND_STREAM,"--target",self.nodes["rx"],str(name),stderr=asyncio.subprocess.DEVNULL)
                started=time.monotonic()
                try: await asyncio.wait_for(child.wait(),min(600,max(1,int(options.get("seconds",60)))))
                except TimeoutError: pass
                if ref in self.calls: await self.action("hangup",ref,{})
            except (OSError,RuntimeError,ValueError):
                # The handset must regain audio if the desktop cannot deliver the greeting.
                if self.gateway:
                    with contextlib.suppress(Exception):await self.profile(False)
            finally:
                if child and child.returncode is None:
                    with contextlib.suppress(ProcessLookupError):child.terminate()
                    await child.wait()
                if name and started and name.is_file() and name.stat().st_size>44:
                    await saved(name.name,max(1,round(time.monotonic()-started)))
                self.mail_ref=None; self.mail=None
        self.mail=asyncio.create_task(work())
        self.mail.add_done_callback(lambda task: None if task.cancelled() else task.exception())
