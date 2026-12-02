"""Data-only WebRTC via libdatachannel's stable C API. No TURN, SDP logging or media capture."""
import ctypes as C
import ctypes.util
import json
import queue
import re
import threading
import time

I=C.c_int; P=C.c_void_p; S=C.c_char_p
STUN=("stun:stun.l.google.com:19302","stun:stun.cloudflare.com:3478")
class Config(C.Structure):
    _fields_=[("iceServers",C.POINTER(S)),("iceServersCount",I),("proxyServer",S),("bindAddress",S),
        ("certificateType",I),("iceTransportPolicy",I),("enableIceTcp",C.c_bool),("enableIceUdpMux",C.c_bool),
        ("disableAutoNegotiation",C.c_bool),("forceMediaTransport",C.c_bool),("portRangeBegin",C.c_uint16),
        ("portRangeEnd",C.c_uint16),("mtu",I),("maxMessageSize",I)]
GATHER=C.CFUNCTYPE(None,I,I,P); GOT_DC=C.CFUNCTYPE(None,I,I,P)
DESC=C.CFUNCTYPE(None,I,S,S,P); SIMPLE=C.CFUNCTYPE(None,I,P); MSG=C.CFUNCTYPE(None,I,P,I,P)

def library():
    lib=C.CDLL(ctypes.util.find_library("datachannel") or "libdatachannel.so.0.24")
    specs={"CreatePeerConnection":([C.POINTER(Config)],I),"SetGatheringStateChangeCallback":([I,GATHER],I),
        "SetDataChannelCallback":([I,GOT_DC],I),"SetLocalDescriptionCallback":([I,DESC],I),"SetOpenCallback":([I,SIMPLE],I),
        "SetClosedCallback":([I,SIMPLE],I),"SetMessageCallback":([I,MSG],I),"SetLocalDescription":([I,S],I),
        "SetRemoteDescription":([I,S,S],I),"AddRemoteCandidate":([I,S,S],I),"GetLocalDescription":([I,P,I],I),
        "CreateDataChannel":([I,S],I),"GetDataChannelLabel":([I,P,I],I),"IsOpen":([I],C.c_bool),
        "GetBufferedAmount":([I],I),"SendMessage":([I,P,I],I),"DeleteDataChannel":([I],I),
        "ClosePeerConnection":([I],I),"DeletePeerConnection":([I],I),"InitLogger":([I,P],None)}
    for name,(params,result) in specs.items():
        fn=getattr(lib,"rtc"+name);fn.argtypes=params;fn.restype=result
    lib.rtcInitLogger(0,None)
    return lib

def valid_sdp(s):
    if not isinstance(s,str) or not 100<=len(s)<=45000 or "\x00" in s:raise ValueError("Invalid internet connection details")
    lines=s.splitlines()
    if ([x.split(" ",1)[0] for x in lines if x.startswith("m=")]!=["m=application"] or
        not any(re.fullmatch(r"a=fingerprint:sha-256 (?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}",x,re.I) for x in lines) or
        not any(x.startswith("a=candidate:") for x in lines) or any(" typ relay" in x for x in lines)):
        raise ValueError("Expected a direct authenticated data channel")
    return s
def check(v):
    if v<0:raise OSError("Could not establish a direct internet connection")
    return v

class Peer:
    def __init__(self,label,address,ontext,onbinary=None,servers=STUN):
        self.lib=library(); self.label=label.encode();self.ontext=ontext;self.onbinary=onbinary
        self.open=threading.Event();self.gather=threading.Event();self.desc=threading.Event();self.closed=threading.Event()
        self.callbacks=[];self.dc=-1;self.pc=-1
        # The file PC is permanently bound to the source address of the approved default interface.
        hosts=(S*len(servers))(*(s.encode() for s in servers));config=Config(iceServers=hosts,iceServersCount=len(servers),
            bindAddress=address.encode(),disableAutoNegotiation=True,maxMessageSize=65536)
        self.pc=check(self.lib.rtcCreatePeerConnection(C.byref(config)))
        try:
            self.callback("SetGatheringStateChangeCallback",self.pc,GATHER,lambda _,s,p:self.gather.set() if s==2 else None)
            self.callback("SetLocalDescriptionCallback",self.pc,DESC,lambda *_:self.desc.set())
            self.callback("SetDataChannelCallback",self.pc,GOT_DC,lambda _,dc,p:self.attach(dc))
        except BaseException:self.close();raise
    def callback(self,name,id,typ,fn):
        def guarded(*a):
            if self.closed.is_set():return
            try:fn(*a)
            except Exception:self.closed.set()
        cb=typ(guarded);self.callbacks.append(cb);check(getattr(self.lib,"rtc"+name)(id,cb))
    def attach(self,dc):
        label=C.create_string_buffer(96);check(self.lib.rtcGetDataChannelLabel(dc,label,96))
        if self.dc>=0 or label.value!=self.label:raise ValueError("Unexpected data channel")
        self.dc=dc
        self.callback("SetOpenCallback",dc,SIMPLE,lambda *_:self.open.set())
        self.callback("SetClosedCallback",dc,SIMPLE,lambda *_:self.closed.set())
        self.callback("SetMessageCallback",dc,MSG,self.receive)
        if self.lib.rtcIsOpen(dc):self.open.set()
    def receive(self,dc,ptr,n,_):
        if n<0:
            raw=C.string_at(ptr)
            if len(raw)>65536:return
            m=json.loads(raw)
            if not isinstance(m,dict):return
            if m.get("op")=="ice":
                line=m.get("candidate","");mid=m.get("mid","")
                if isinstance(line,str) and 12<len(line)<=1600 and mid in ("0","data") and line.startswith("candidate:") and not any(s in line for s in ("\n","\r","\x00"," typ relay")):
                    self.lib.rtcAddRemoteCandidate(self.pc,line.encode(),mid.encode())
            else:self.ontext(m)
        elif self.onbinary and 0<n<=16384:self.onbinary(C.string_at(ptr,n))
    def offer(self):
        self.attach(check(self.lib.rtcCreateDataChannel(self.pc,self.label)));return self.local("offer")
    def answer(self,sdp):
        check(self.lib.rtcSetRemoteDescription(self.pc,valid_sdp(sdp).encode(),b"offer"));return self.local("answer")
    def finish(self,sdp):check(self.lib.rtcSetRemoteDescription(self.pc,valid_sdp(sdp).encode(),b"answer"))
    def local(self,typ):
        check(self.lib.rtcSetLocalDescription(self.pc,typ.encode()))
        if not self.desc.wait(4):raise OSError("Direct negotiation timed out")
        self.gather.wait(8)
        out=C.create_string_buffer(49152);check(self.lib.rtcGetLocalDescription(self.pc,out,len(out)))
        return valid_sdp(out.value.decode())
    def send(self,data,as_text=False):
        if self.dc<0 or self.closed.is_set() or not self.open.is_set() or self.lib.rtcGetBufferedAmount(self.dc)>262144:return False
        return self.lib.rtcSendMessage(self.dc,data,-1 if as_text else len(data))>=0
    def text(self,msg):return self.send(json.dumps(msg,separators=(",",":")).encode(),True)
    def close(self):
        self.closed.set()
        if self.pc>=0:
            self.lib.rtcClosePeerConnection(self.pc)
            if self.dc>=0:self.lib.rtcDeleteDataChannel(self.dc);self.dc=-1
            self.lib.rtcDeletePeerConnection(self.pc);self.pc=-1
