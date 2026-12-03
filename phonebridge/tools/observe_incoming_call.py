#!/usr/bin/env python3
"""Passive incoming-call and ringtone observations. Never registers as presenter or retains personal call data."""
import argparse
import array
import json
import math
import os
from pathlib import Path
import selectors
import socket
import subprocess as sp
import time

SOCK=Path(os.environ['XDG_RUNTIME_DIR'])/'phonebridge/control.sock'
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--ring-audio',action='store_true')
    p.add_argument('--routes',action='store_true',help='show changes to phone and ringtone playback routing, without capturing sound')
    opt=p.parse_args()
    start=time.monotonic();observed=set();incoming=False;end=start+300;reading=None;level=0;last=0;sample_count=0;remainder=b''
    def emit(event,**fields):
        key=(event,tuple(fields.items()))
        if key not in observed:print(json.dumps({'seconds':round(time.monotonic()-start,2),'observed':event,**fields}),flush=True);observed.add(key)
    def pulse(kind):return json.loads(sp.check_output(['pactl','-f','json','list',kind],timeout=2))
    last_routes=None;route_tick=0
    def trace_routes():
        nonlocal last_routes,route_tick
        if time.monotonic()-route_tick<.45:return
        route_tick=time.monotonic()
        def bt_owner(label):
            low=label.lower()
            return next((model for model in ('S24','S26','Technics') if model.lower() in low),'Other Bluetooth device')
        objects=json.loads(sp.check_output(['pw-dump'],timeout=3))
        nodes={obj['id']:obj['info']['props'] for obj in objects if obj['type'].endswith(':Node')}
        links=[(obj['info']['output-node-id'],obj['info']['input-node-id']) for obj in objects
               if obj['type'].endswith(':Link') and obj['info']['state'] in ('paused','active')]
        owners=[o['info']['props'].get('application.name','').split('.')[-1] for o in objects
                if o['type'].endswith(':Client') and o['info']['props'].get('application.id')=='dev.localworkbench.PhoneBridge.CallOwner']
        cards={c['name'].removeprefix('bluez_card.').replace('_','').upper():bt_owner(c.get('properties',{}).get('device.description',''))
               for c in pulse('cards') if c['name'].startswith('bluez_card.')}
        rows=[]
        for id,props in nodes.items():
            hear=props.get('media.class')=='Stream/Output/Audio'
            if props.get('application.id')=='dev.localworkbench.PhoneBridge.Ringtone':source='PhoneBridge ringtone'
            elif props.get('api.bluez5.profile')=='headset-audio-gateway':
                source=cards.get(props.get('api.bluez5.address','').replace(':','').upper(),'Other phone')+(' playback' if hear else ' microphone')
            else:continue
            attached={b if hear else a for a,b in links if (a if hear else b)==id}
            paths=tuple(sorted(set(bt_owner(nodes[n].get('node.description','')) if nodes[n].get('node.name','').startswith('bluez_')
                                   else 'Desktop audio device' for n in attached if n in nodes)))
            rows.append((source,paths))
        claim=tuple(sorted(cards.get(o,'Paired handset') for o in owners))
        now=(claim,tuple(sorted(rows)),tuple(sorted(cards.values())))
        if now!=last_routes:
            print(json.dumps({'seconds':round(time.monotonic()-start,2),'observed':'Call audio routes','callOwner':claim,
                              'bluetoothCards':now[2],'streams':[{'stream':name,'linkedDevices':devices} for name,devices in now[1]]}),flush=True)
            last_routes=now
    def read_audio():
        nonlocal reading,last
        if time.monotonic()-last<.4:return
        last=time.monotonic()
        for stream in pulse('sink-inputs'):
            props=stream.get('properties',{});pid=str(props.get('application.process.id',''))
            if not pid.isdigit():continue
            try:args=(Path('/proc')/pid/'cmdline').read_bytes().split(b'\0')
            except OSError:continue
            if b'--audio-client-name=Phone Companion' not in args and props.get('application.id')!='dev.localworkbench.PhoneBridge.Ringtone':continue
            dest=next((x for x in pulse('sinks') if str(x['index'])==str(stream['sink'])),None)
            if not dest:return
            name=dest.get('name','');monitor=dest.get('monitor_source','');monitor=monitor if isinstance(monitor,str) and not monitor.isdigit() else name+'.monitor'
            levels=tuple(v.get('value_percent','') for v in stream.get('volume',{}).values())
            emit('Desktop ringtone stream',output=dest.get('description',''),muted=bool(dest['mute'] or stream['mute']),corked=bool(stream['corked']),streamVolume=levels)
            if reading:return
            reading=sp.Popen(['parec','--raw','--monitor-stream='+str(stream['index']),'--device='+monitor,'--rate=8000','--channels=1','--format=s16le','--latency-msec=50'],stdout=sp.PIPE,stderr=sp.DEVNULL)
            os.set_blocking(reading.stdout.fileno(),False);return
    def brief():
        with socket.socket(socket.AF_UNIX) as q:
            q.settimeout(3);q.connect(str(SOCK));q.sendall(b'{"op":"status"}\n');return json.loads(q.makefile('rb').readline())
    try:
        initial=brief();assert not initial['activeCalls'] and initial['connected'] and initial['interface']=='pb-share0';emit('Authenticated phone-owned link')
        with socket.socket(socket.AF_UNIX) as s,selectors.DefaultSelector() as sel:
            s.connect(str(SOCK));s.sendall(b'{"op":"subscribe"}\n');sel.register(s,selectors.EVENT_READ);buf=b'';ended=False
            while time.monotonic()<end:
                for _,mask in sel.select(.15):
                    block=s.recv(262144)
                    if not block:raise ConnectionError('Desktop observation ended')
                    buf+=block
                    while b'\n' in buf:
                        raw,buf=buf.split(b'\n',1);row=json.loads(raw);e=row.get('event');d=row.get('data',{})
                        if e=='state':
                            live=any(c.get('direction')=='incoming' and c.get('state') in ('INCOMING','RINGING','WAITING') for c in d.get('calls',[]))
                            if live:
                                incoming=True;emit('Incoming call in desktop state',desktopMode=d.get('status',{}).get('desktopMode'),awake=d.get('desktop',{}).get('awake'),unlocked=d.get('desktop',{}).get('unlocked'),ringState=d.get('ringtone'),protected=any(c.get('protected') for c in d.get('calls',[]) if c.get('direction')=='incoming'))
                        elif e in ('call.incoming','call.updated') and d.get('direction')=='incoming' and d.get('state') in ('INCOMING','RINGING','WAITING'):
                            incoming=True;emit('Incoming call event')
                        elif e=='present' and incoming:emit('Desktop widget presentation requested')
                        elif e=='ringtone.requested':emit(e,source=d.get('source'),output=d.get('output'),volume=d.get('volume'))
                        elif e in ('ringtone.started','ringtone.stopped'):emit(e,state=d.get('state',''))
                        elif e=='call.ended' and incoming:emit('Call ended on desktop');ended=True
                if opt.routes:trace_routes()
                if incoming and opt.ring_audio:
                    if not ended:read_audio()
                    if reading:
                        try:raw=os.read(reading.stdout.fileno(),64000)
                        except BlockingIOError:raw=b''
                        if raw:
                            raw=remainder+raw;n=len(raw)//2*2;remainder=raw[n:]
                            samples=array.array('h');samples.frombytes(raw[:n]);sample_count+=len(samples);level=max(level,math.sqrt(sum(v*v for v in samples)/max(1,len(samples))))
                if ended:
                    if opt.ring_audio:emit('Ringtone stream signal',peakWindowRms=round(level),scale=32768,samples=sample_count)
                    if opt.routes:
                        for _ in range(5):time.sleep(.45);trace_routes()
                    return
            raise TimeoutError('No completed incoming call in the observation window')
    finally:
        if reading:
            reading.terminate();reading.wait(timeout=3)
if __name__=='__main__':main()
