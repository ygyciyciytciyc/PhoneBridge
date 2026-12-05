"""Per-file authenticated handoff, consent and resumable byte stream shared with PhoneBridge for Android."""
import contextlib
import hmac
import json
import os
from pathlib import Path
import queue
import re
import secrets
import socket
import subprocess as sp
import tempfile
import threading
import time
from file_rtc import Peer, library

class Stopped(ValueError): pass
_CHOICES=("ask","always","block")
def settings_path():
    return Path(os.environ.get("XDG_CONFIG_HOME") or Path.home()/".config")/"phonebridge/file-network.json"
def settings():
    try:
        v=json.loads(settings_path().read_text());return (v["enabled"] is True,v["mobile"] if v["mobile"] in _CHOICES else "block")
    except FileNotFoundError:return True,"ask"
    except (OSError,ValueError,TypeError,KeyError):return False,"block"
def always():
    path=settings_path();path.parent.mkdir(parents=True,exist_ok=True,mode=0o700)
    enabled,mobile=settings()
    if not enabled or mobile=="block":raise Stopped("Internet continuation is disabled")
    with tempfile.NamedTemporaryFile(mode="w",dir=path.parent,delete=False) as f:
        try:
            json.dump({"enabled":enabled,"mobile":"always"},f);f.flush();os.fsync(f.fileno());os.replace(f.name,path)
        finally:Path(f.name).unlink(missing_ok=True)
def active_path():
    # Kernel route lookup only. No probe or file data goes to this address.
    for family,target in (("-4","1.1.1.1"),("-6","2606:4700:4700::1111")):
        try:
            row=json.loads(sp.check_output(["ip","-j",family,"route","get",target],timeout=2,stderr=sp.DEVNULL))[0]
            dev=row["dev"];addr=row["prefsrc"]
            if not re.fullmatch(r"[a-zA-Z0-9._-]{1,15}",dev) or dev.startswith(("p2p","lo","tun","wg")):continue
            val=sp.check_output(["nmcli","-g","GENERAL.TYPE,GENERAL.METERED","device","show",dev],text=True,timeout=2,stderr=sp.DEVNULL).splitlines()
            kind=val[0];meter=val[-1].lower()
            if kind not in ("wifi","802-11-wireless","ethernet","802-3-ethernet","gsm","cdma","wwan","bluetooth"):continue
            return dev,addr,kind in ("gsm","cdma","wwan","bluetooth") or not (meter=="no" or meter.startswith("no ("))
        except (OSError,ValueError,KeyError,IndexError,sp.SubprocessError):pass
    return None

def notice(message):
    try:sp.run(["notify-send","--app-name=PhoneBridge","File transfer connection",message],timeout=2,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
    except (OSError,sp.SubprocessError):pass
def consent(choice_once,metered):
    enabled,policy=settings()
    if not enabled:raise Stopped("Internet continuation is disabled")
    if not metered:return choice_once
    if policy=="block":raise Stopped("Mobile data is blocked. The partial file was kept.")
    if policy=="always" or choice_once:return True
    try:
        ans=sp.run(["zenity","--question","--title=PhoneBridge file transfer","--text=Wi-Fi Direct disconnected. Continuing this transfer may use your mobile data allowance.",
            "--ok-label=Continue this time","--cancel-label=Abort","--extra-button=Always continue"],capture_output=True,text=True,timeout=120)
    except (OSError,sp.SubprocessError):raise Stopped("Mobile transfer was not approved")
    enabled,policy=settings()
    if not enabled or policy=="block":raise Stopped("Mobile continuation was disabled")
    if ans.stdout.strip()=="Always continue":always();return True
    if ans.returncode==0 and not ans.stdout.strip():return True
    raise Stopped("Mobile transfer stopped. The partial file was kept.")

class Pipe:
    def __init__(self,safe):
        self.safe=safe;self.queue=queue.Queue(272);self.buf=b"";self.sent=self.ack=self.used=self.last_ack=0
        self.last=time.monotonic();self.stop=threading.Event();self.rtc=None
    def accept(self,b):
        try:self.queue.put_nowait(b);self.last=time.monotonic()
        except queue.Full:self.stop.set()
    def message(self,m):
        n=m.get("bytes")
        if m.get("op")!="credit":return
        if type(n) is int and self.ack<=n<=self.sent:self.ack=n;self.last=time.monotonic()
        else:self.stop.set()
    def check(self):
        if self.stop.is_set() or self.rtc.closed.is_set() or time.monotonic()-self.last>90 or not self.safe():raise OSError("Internet file connection interrupted")
    def read(self,n):
        if not n:return b""
        self.check()
        while not self.buf:
            self.check()
            try:self.buf=self.queue.get(timeout=.15)
            except queue.Empty:pass
        b,self.buf=self.buf[:n],self.buf[n:];self.used+=len(b)
        if self.used-self.last_ack>=32768 and self.rtc.text({"op":"credit","bytes":self.used}):self.last_ack=self.used
        return b
    def write(self,data):
        offset=0
        while offset<len(data):
            self.check();part=data[offset:offset+16384]
            if self.sent+len(part)-self.ack>262144:time.sleep(.008);continue
            self.sent+=len(part)
            if not self.rtc.send(part):self.sent-=len(part);time.sleep(.008);continue
            offset+=len(part);self.last=time.monotonic()
        return offset
    def flush(self):pass

class Handoff:
    def __init__(self,g,sender,drop,local_iface,route=active_path,peer_factory=Peer,inform=notice):
        self.unmetered=g.get("localUnmetered") is True
        self.id=g["id"];self.sender=sender;self.drop=drop;self.local_iface=local_iface;self.route=route;self.make=peer_factory;self.inform=inform
        self.release_nearby=lambda:None;self.signal=None;self.key="";self.armed=False;self.local=True;self.once=False;self.round=0;self.pipe=None
        self.cancelled=threading.Event();self.closed=threading.Event();self.events=queue.Queue(48);self.held=[];self.method=""
    def live(self):
        if self.cancelled.is_set() or self.closed.is_set() or not settings()[0]:raise Stopped("Internet continuation ended. The partial file was kept.")
    def message(self,m):
        if m.get("id")!=self.id or not isinstance(m.get("key"),str) or not hmac.compare_digest(self.key,m["key"]):return
        op=m.get("op")
        if op=="abort":
            self.cancelled.set()
            if self.pipe:self.pipe.stop.set()
            if self.armed and self.local:self.drop()
        elif op=="localOnly":
            self.armed=False
            if not self.local:self.cancelled.set()
        elif op=="switch" and self.armed and self.local:self.drop()
        elif op=="retry" and self.pipe and m.get("round")==self.round:self.pipe.stop.set()
        elif op in ("ready","offer","answer","dataReady","done"):
            try:self.events.put_nowait(m)
            except queue.Full:self.cancelled.set()
    def msg(self,op,epoch=0,value=""):return {"op":op,"id":self.id,"key":self.key,"round":epoch,"value":value}
    def send(self,m):
        end=time.monotonic()+35
        while time.monotonic()<end:
            self.live()
            if self.signal.text(m):return
            time.sleep(.08)
        raise OSError("No direct internet control connection")
    def wait(self,op,epoch,seconds=145):
        end=time.monotonic()+seconds
        while time.monotonic()<end:
            self.live()
            for i,m in enumerate(self.held):
                if (m.get("op"),m.get("round"))==(op,epoch):return self.held.pop(i)
            try:m=self.events.get(timeout=.15)
            except queue.Empty:continue
            if (m.get("op"),m.get("round"))==(op,epoch):return m
            if type(m.get("round")) is int and m["round"]>=epoch and len(self.held)<30:self.held.append(m)
        raise TimeoutError("The other device did not complete the internet handoff")
    def ticket(self,s):
        return json.dumps({"v":1,"id":self.id,"key":self.key,"sdp":s},separators=(",",":")).encode()
    def parse(self,b):
        m=json.loads(b)
        if m.get("v")!=1 or m.get("id")!=self.id or not re.fullmatch(r"[A-Za-z0-9_-]{32}",m.get("key","")):raise ValueError("Invalid internet invitation")
        return m
    def create_signal(self):
        self.live();path=self.route()
        if not path or path[0]==self.local_iface:raise OSError("No separate internet route")
        self.signal=self.make("pb-files-control-1",path[1],self.message)
    def setup(self,read,write):
        def optional(fn):
            try:return fn()
            except (OSError,ValueError,KeyError,TypeError):return b"local"
        if self.sender:
            choice=read()
            if choice not in (b"internet",b"local"):raise ValueError("Invalid connection choice")
            def offer():
                self.key=secrets.token_urlsafe(24);self.create_signal();return self.ticket(self.signal.offer())
            value=optional(offer) if choice==b"internet" else b"local";write(value)
            if value==b"local":return
            ans=read()
            if ans==b"local":return
            def finish():
                m=self.parse(ans)
                if not hmac.compare_digest(m["key"],self.key):raise ValueError("Wrong transfer key")
                self.signal.finish(m["sdp"]);return b"ready"
            state=optional(finish);write(state);self.armed=state==b"ready"
        else:
            write(b"internet" if settings()[0] else b"local");offer=read()
            if offer==b"local":return
            def answer():
                m=self.parse(offer);self.key=m["key"];self.create_signal();return self.ticket(self.signal.answer(m["sdp"]))
            value=optional(answer);write(value)
            if value!=b"local":self.armed=read()==b"ready"
    def event(self,text):
        self.method=text
        print("PB_ROUTE "+json.dumps({"method":text}),file=__import__("sys").stderr,flush=True)
    def resume(self,work):
        self.live();self.local=False
        self.event("Preparing internet P2P");self.inform("Wi-Fi Direct disconnected. Preparing a direct internet connection.")
        self.release_nearby()
        if not self.signal.open.wait(35):raise OSError("No direct internet path. The partial file was kept.")
        self.send(self.msg("switch"))
        for epoch in range(1,4):
            self.round=epoch;self.live();end=time.monotonic()+20
            path=self.route()
            while not path and time.monotonic()<end:self.live();time.sleep(.25);path=self.route()
            if not path or path[0]==self.local_iface:raise OSError("No eligible internet route")
            if self.unmetered and path[2]:raise Stopped("Waiting for an unmetered transfer connection")
            self.once=consent(self.once,path[2])
            last_check=[0.,False]
            def safe():
                self.live()
                if time.monotonic()-last_check[0]>.25:
                    now=self.route();last_check[:]=[time.monotonic(),bool(now and now[:2]==path[:2] and (not now[2] or not self.unmetered and self.once and settings()[1]!="block"))]
                return last_check[1]
            pipe=Pipe(safe);self.pipe=pipe;rtc=self.make("pb-files-data-1",path[1],pipe.message,pipe.accept);pipe.rtc=rtc
            try:
                self.send(self.msg("ready",epoch));self.wait("ready",epoch)
                if self.sender:
                    self.send(self.msg("offer",epoch,rtc.offer()));rtc.finish(self.wait("answer",epoch)["value"])
                else:self.send(self.msg("answer",epoch,rtc.answer(self.wait("offer",epoch)["value"])))
                if not rtc.open.wait(24) or not safe():raise OSError("No direct internet path")
                self.send(self.msg("dataReady",epoch));self.wait("dataReady",epoch)
                self.event("Internet P2P · "+("metered" if path[2] else "unmetered"));self.inform("The transfer is continuing over "+("metered data." if path[2] else "your internet connection."))
                value=work(pipe)
                if self.sender:self.send(self.msg("done",epoch));time.sleep(.45)
                else:
                    with contextlib.suppress(TimeoutError):self.wait("done",epoch,4.5)
                return value
            except (TimeoutError,ConnectionError,OSError) as exc:
                self.live();self.signal.text(self.msg("retry",epoch))
                if epoch==3:raise OSError("Internet transfer interrupted. Retry to resume.") from exc
            finally:pipe.stop.set();self.pipe=None;rtc.close()
    def close(self,failed=False):
        if failed and self.signal and self.armed:self.signal.text(self.msg("abort",self.round))
        self.closed.set()
        if self.pipe:self.pipe.stop.set()
        if self.signal:self.signal.close()
