#!/usr/bin/env python3
"""Simulate absence of the paired desktop, then send over a newly authenticated P2P group. No taps on the phone."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess as sp
import tempfile
import time
import uuid
from galaxy_usb import usb_serial


def run(*args,timeout=12):return sp.check_output(args,text=True,timeout=timeout).strip()
def ctl(op,**values):return json.loads(run('companionctl',op,json.dumps(values)))
def wait_for(test,seconds,description):
    until=time.monotonic()+seconds
    while time.monotonic()<until:
        try:
            if value:=test():return value
        except (OSError,ValueError,sp.SubprocessError):pass
        time.sleep(1)
    raise TimeoutError(description)

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--cycles',type=int,choices=range(1,6),default=1);p.add_argument('--away-seconds',type=int,choices=range(15,301),default=45);opt=p.parse_args()
    usb=['adb','-s',usb_serial(),'shell'];nm=lambda f,dev:run('nmcli','--escape','no','-g',f,'device','show',dev)
    state=Path.home()/'.local/state/phonebridge/p2p-profile';ident=str(uuid.UUID(state.read_text().strip()));unit='phonebridge.service'
    for cycle in range(opt.cycles):
        st=ctl('status');assert st['connected'] and st['activeCalls']==0 and ctl('files.status')['phase'] not in ('Sending','Receiving')
        active=run('nmcli','-t','-f','UUID,TYPE,DEVICE','connection','show','--active').splitlines()
        phone_owner=st['interface']=='pb-share0'
        adapter=None if phone_owner else next(line.split(':')[2] for line in active if line.startswith(ident+':wifi-p2p:'))
        if adapter:assert nm('GENERAL.CON-UUID',adapter)==ident and nm('GENERAL.IP-IFACE',adapter)==st['interface']
        normal_wifi=[(line.split(':')[0],line.split(':')[2]) for line in active if ':802-11-wireless:' in line]
        original_routes=json.loads(run('ip','-j','-4','route','show','default'))
        try:
            run('systemctl','--user','stop',unit)
            if adapter:
                if nm('GENERAL.CON-UUID',adapter)==ident:run('nmcli','--wait','12','connection','down','uuid',ident,timeout=16)
                assert nm('GENERAL.CON-UUID',adapter) in ('','--')
            else:
                wait_for(lambda:not Path('/sys/class/net/pb-share0').exists(),15,'The dedicated station did not leave the group')
            time.sleep(opt.away_seconds)
        finally:run('systemctl','--user','start',unit)
        begin=time.monotonic();wait_for(lambda:ctl('status').get('connected'),200,'No unattended return to the saved PC')
        link=json.loads(run('python3','-B',str(Path(__file__).resolve().parents[1]/'backend/tests/direct_status.py'),timeout=55))
        assert link['freshDeviceStatusAcknowledged'] and link['galaxyIsP2pOwner']==phone_owner and link['associatedStationAuthorized']
        assert all(nm('GENERAL.CON-UUID',w)==p for p,w in normal_wifi)
        seconds=round(time.monotonic()-begin,1);assert json.loads(run('ip','-j','-4','route','show','default'))==original_routes
        name='PB-return-'+str(uuid.uuid4())+'.pbtrip';data=('PhoneBridge unattended return '+name).encode();sha=hashlib.sha256(data).hexdigest();remote='/sdcard/Download/'+name
        assert sp.run(usb+['test','-e',remote],capture_output=True,timeout=5).returncode==1
        with tempfile.TemporaryDirectory() as temp:
            path=Path(temp)/name;path.write_bytes(data);offer=ctl('files.send',paths=[str(path)]);assert offer['ok'],offer
            def delivered():
                f=ctl('files.status')
                if f['phase']=='Failed':raise RuntimeError('Transfer failed: '+f['message'])
                return f['phase']=='Sent' and f['fileCount']==1
            wait_for(delivered,150,'No saved receipt for the desktop probe')
            assert run(*usb,'sha256sum',remote).split()[0]==sha
            run(*usb,'rm',remote)
        print(json.dumps(dict(cycle=cycle+1,awaySeconds=opt.away_seconds,reconnectedSeconds=seconds,phoneIsOwner=phone_owner,group=link['tlsListener'],sha256=sha,defaultUplink=link['defaultUplink'],regularWifiPreserved=bool(normal_wifi))),flush=True)

if __name__=='__main__':main()
