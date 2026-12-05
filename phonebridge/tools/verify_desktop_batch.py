#!/usr/bin/env python3
"""Transfer unique synthetic files to and from the paired PC. Only USB test commands cross ADB."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess as sp
import tempfile
import time
import uuid
from galaxy_usb import usb_serial


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--count',default=100,type=int,choices=range(1,2049),metavar='1..2048');p.add_argument('--queued',action='store_true');p.add_argument('--overnight-return',action='store_true',help='Return via Android’s background scheduler inside a temporary overnight window');opts=p.parse_args();count=opts.count
    if opts.overnight_return and not opts.queued:p.error('--overnight-return requires --queued')
    args=['adb','-s',usb_serial(),'shell'];pkg='dev.localworkbench.phonebridge';ident=str(uuid.uuid4());tag='PB-pc-'+ident
    def ctl(op,**params):return json.loads(sp.check_output(['companionctl',op,json.dumps(params)],text=True,timeout=10))
    downloads=Path(sp.check_output(['xdg-user-dir','DOWNLOAD'],text=True).strip());assert downloads.is_absolute() and downloads!=Path.home()
    expected={f'{tag}-{i}.pbbatch':f'{tag}/{i}'.encode() for i in range(count)}
    rules=Path.home()/'.config/phonebridge/receiving-folders.json'
    if rules.exists() and 'pbbatch' in json.loads(rules.read_text()):raise ValueError('The fixture extension has a custom destination')
    assert all(not (downloads/name).exists() for name in expected)
    original=ctl('files.status');assert original['phase'] not in ('Sending','Receiving') and ctl('status')['activeCalls']==0
    old=original['maxFiles'];digest=hashlib.sha256(b''.join(expected.values())).hexdigest();proc=None;queue_id=None
    def log():return sp.check_output(args+['logcat','-d','-b','main','-s','PBBatchTest:I','*:S'],text=True,timeout=15)
    try:
        if count>old:assert ctl('files.limit.set',maxFiles=count)['ok']
        with tempfile.TemporaryDirectory() as work:
            paths=[]
            for name,data in expected.items():
                path=Path(work)/name;path.write_bytes(data);paths.append(str(path))
            proc=sp.Popen(args+['am','instrument','-w','-r','-e','class',pkg+'.DesktopBatchTest','-e','desktopBatchId',ident,'-e','desktopBatchCount',str(count),'-e','desktopQueued','yes' if opts.queued else 'no','-e','desktopOvernight','yes' if opts.overnight_return else 'no',pkg+'.test/androidx.test.runner.AndroidJUnitRunner'],stdout=sp.PIPE,text=True)
            deadline=time.monotonic()+165
            while 'Ready '+tag not in log():
                if proc.poll() is not None:raise AssertionError(proc.communicate()[0][-2000:])
                if time.monotonic()>deadline:raise TimeoutError('Desktop link did not authenticate')
                time.sleep(.5)
            before=ctl('status');assert before['connected']
            if opts.queued:
                target=ctl('files.status')['connectedPhoneId'];assert target
                offered=ctl('files.queue.add',phone=target,timing='at',at=int(time.time()*1000)+4500,priority='high',paths=paths)
                assert offered['ok'],offered
                queue_id=offered['id'];assert any(r['id']==queue_id and not r.get('started') for r in ctl('files.status')['queue'])
            else:offered=ctl('files.send',paths=paths);assert offered['ok'],offered
            end=time.monotonic()+345
            while ctl('files.status')['phase']!='Sent':
                stage=ctl('files.status');assert stage['phase']!='Failed',stage['message']
                if time.monotonic()>end:raise TimeoutError('Phone did not confirm delivery')
                time.sleep(.3)
            sp.run(args+['run-as',pkg,'touch','cache/'+tag+'.confirmed'],check=True)
            report=proc.communicate(timeout=430)[0];assert 'OK (1 test)' in report,report[-2000:]
            status=ctl('files.status');assert status['phase']=='Received' and status['fileCount']==count and status['route']['interface']==before['interface']
            actual=hashlib.sha256()
            for name,data in expected.items():
                copy=(downloads/name).read_bytes();assert copy==data;actual.update(copy)
            assert actual.hexdigest()==digest and ('Received '+tag+' sha256='+digest) in log()
            print(f'Verified {count} files in each direction; bytes={sum(map(len,expected.values()))} SHA-256={digest} group owner={"phone" if before["listenAddress"]=="192.168.49.250" else "PC"} interface={before["interface"]}',flush=True)
    finally:
        if queue_id and any(r['id']==queue_id for r in ctl('files.status')['queue']):ctl('files.queue.cancel',id=queue_id)
        if proc and proc.poll() is None:
            sp.run(args+['run-as',pkg,'touch','cache/'+tag+'.stop'],timeout=8,check=False)
            try:proc.communicate(timeout=30)
            except sp.TimeoutExpired:proc.terminate();proc.wait(timeout=5)
        for name,data in expected.items():
            copy=downloads/name
            if copy.is_file() and copy.read_bytes()==data:copy.unlink()
        if count>old:assert ctl('files.limit.set',maxFiles=old)['ok']

if __name__=='__main__':main()
