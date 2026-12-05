#!/usr/bin/env python3
"""Opt-in role probe. Temporarily join the Galaxy's group over PC Wi-Fi and restore the original Wi-Fi profile."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess as sp
import sys
import tempfile
import time
import uuid
from unittest.mock import patch
from galaxy_usb import usb_serial
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'backend/wifi'))
import receive_share as rx
from wifi_p2p import group_frequency, p2p_device, STATE, saved_peer

def run(*args,timeout=15):return sp.check_output(args,text=True,timeout=timeout).strip()
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--temporary-wifi-switch',action='store_true',required=True);p.parse_args()
    usb=['adb','-s',usb_serial()];pkg='dev.localworkbench.phonebridge';tag=str(uuid.uuid4());name='PB-owner-'+tag+'.pbowner';data=('Physical S26 owner test '+tag).encode();sha=hashlib.sha256(data).hexdigest()
    state=json.loads(run('companionctl','status'));assert state['activeCalls']==0 and state['sharing']['phase'] not in ('Sending','Receiving')
    dev=p2p_device();iface=dev.removeprefix('p2p-dev-');old=run('nmcli','-g','GENERAL.CON-UUID','device','show',iface);uuid.UUID(old)
    ethernet=lambda:min(json.loads(run('ip','-j','-4','route','show','default')),key=lambda x:x.get('metric',0))['dev'];uplink=ethernet();assert uplink!=iface and run('nmcli','-g','GENERAL.TYPE','device','show',uplink)=='ethernet'
    pcprofile=(STATE/'p2p-profile').read_text().strip();saved_peer(dev,pcprofile);before=run('nmcli','-g','GENERAL.AUTOCONNECT','device','show',iface)
    gid=str(uuid.uuid4());proc=None;made=False;frequency=group_frequency(iface)
    try:
        run('systemctl','--user','stop','phonebridge.service')
        pending=run('nmcli','-g','GENERAL.CON-UUID','device','show',dev)
        if pending==pcprofile:run('nmcli','--wait','12','connection','down','uuid',pcprofile,timeout=17)
        else:assert pending in ('','--')
        proc=sp.Popen(usb+['shell','am','instrument','-w','-e','class',pkg+'.PhoneOwnerDesktopTest','-e','phoneOwnerId',tag,'-e','ownerMHz',str(frequency),pkg+'.test/androidx.test.runner.AndroidJUnitRunner'],stdout=sp.PIPE,text=True)
        end=time.monotonic()+80
        while time.monotonic()<end:
            if proc.poll() is not None:raise AssertionError(proc.communicate()[0][-1500:])
            out=sp.run(usb+['exec-out','run-as',pkg,'cat','cache/PB-owner-'+tag+'/ready'],capture_output=True,timeout=5)
            if out.returncode==0 and out.stdout.lstrip().startswith(b"["):break
            time.sleep(.5)
        else:raise TimeoutError('Phone did not form its group')
        first,back=json.loads(out.stdout);del out
        info=run(*usb,'shell','dumpsys','wifip2p');assert 'mWifiP2pInfo groupFormed: true isGroupOwner: true' in info
        actual=int(run(*usb,'exec-out','run-as',pkg,'cat','cache/PB-owner-'+tag+'/frequency'))
        assert actual==0 or 2412<=actual<=7125
        print(f'Galaxy group ready on {actual} MHz (requested {frequency} MHz)',flush=True)
        first['frequency']=actual;rx.nm_profile(first,gid);made=True
        # Ask NetworkManager for the new synthetic SSID before activating its temporary profile.
        sp.run(['nmcli','--wait','8','device','wifi','rescan','ifname',iface,'ssid',first['ssid']],capture_output=True,timeout=12)
        run('nmcli','device','set',iface,'autoconnect','no');run('nmcli','--wait','26','connection','up','uuid',gid,'ifname',iface,timeout=32);assert ethernet()==uplink
        with tempfile.TemporaryDirectory() as test,patch.object(rx,'settings',return_value=(False,'block')):
            root=Path(test);src=root/name;src.write_bytes(data);dest=root/'received';first.update(localUpload=[str(src)],localFiles=[dict(name=name,size=len(data),hash=sha,mime='application/octet-stream')]);a=rx.pull(first,iface,dest);b=rx.pull(back,iface,dest)
            assert a['saved']==b['saved']==1 and (dest/name).read_bytes()==data
        result=proc.communicate(timeout=18)[0];assert 'OK (1 test)' in result,result[-1000:]
        print(json.dumps(dict(owner='S26 Ultra',client='CachyOS',pcInterface=iface,groupOwnerIP=a['senderHost'],bytesEachWay=len(data),sha256=sha,defaultUplink=uplink)),flush=True)
    finally:
        try:
            if made:sp.run(['nmcli','--wait','10','connection','delete','uuid',gid],capture_output=True,timeout=14)
            if run('nmcli','-g','GENERAL.CON-UUID','device','show',iface)!=old:run('nmcli','--wait','30','connection','up','uuid',old,'ifname',iface,timeout=35)
            run('nmcli','device','set',iface,'autoconnect',before)
        finally:
            run('systemctl','--user','start','phonebridge.service');assert ethernet()==uplink and run('nmcli','-g','GENERAL.CON-UUID','device','show',iface)==old
            print('Original Wi-Fi profile and Ethernet route verified.',flush=True)
        if proc and proc.poll() is None:
            try:proc.communicate(timeout=100)
            except sp.TimeoutExpired:proc.terminate();proc.communicate(timeout=5)

if __name__=='__main__':main()
