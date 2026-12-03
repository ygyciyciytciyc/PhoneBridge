"""Socket-activated, single-peer station for the authenticated Android-owned direct group."""
import contextlib
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import select
import signal
import socket
import struct
import subprocess as sp
import sys
import tempfile
import time

STATION = 'pb-share0'
LOCAL = '192.168.49.250'
OWNER = '192.168.49.1'

def credentials(row):
    if (not isinstance(row,dict) or set(row)!={'ssid','passphrase'} or
        not isinstance(row['ssid'],str) or not re.fullmatch(r'DIRECT-[A-F0-9]{2}-PBPH[A-F0-9]{12}',row['ssid']) or
        not isinstance(row['passphrase'],str) or not re.fullmatch(r'[a-zA-Z0-9_-]{43}',row['passphrase'])):
        raise ValueError('Invalid phone-owned group')
    return row['ssid'],row['passphrase']

def run(*args,timeout=5):
    return sp.check_output(args,timeout=timeout,text=True,stderr=sp.DEVNULL).strip()

def conflict(routes):
    for r in routes:
        dst=r.get('dst','default')
        if dst=='default':continue
        network=ipaddress.ip_network(dst,strict=False)
        if any(ipaddress.ip_address(a) in network for a in (LOCAL,OWNER)):return True
    return False

def serve(client,iface,tmp):
    client.settimeout(4)
    with client.makefile('rb',buffering=0) as f:raw=f.readline(150)
    if not raw.endswith(b'\n'):raise ValueError('Incomplete request')
    ssid,password=credentials(json.loads(raw))
    def clear_route():return not conflict(json.loads(run('/usr/bin/ip','-j','-4','route','show','table','all')))
    if not clear_route() or (Path('/sys/class/net')/STATION).exists():raise RuntimeError('The dedicated addresses or station are in use')
    if not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.-]{0,14}',iface) or not re.search(r'^\s*type managed$',run('/usr/bin/iw','dev',iface,'info'),re.M):raise ValueError('Invalid configured Wi-Fi adapter')
    # The udev rule must be present before creating an interface. No other radio is reconfigured.
    rule=Path('/etc/udev/rules.d/86-phonebridge-station.rules')
    if not rule.is_file() or rule.read_text().strip()!='SUBSYSTEM=="net", KERNEL=="pb-share0", ENV{NM_UNMANAGED}="1"':raise ValueError('Dedicated station setup required')
    # Fresh locally administered unicast MAC avoids sharing the regular station's MAC.
    mac=bytes([0x02])+secrets.token_bytes(5);addr=':'.join(f'{v:02x}' for v in mac)
    index=None;child=None
    def ours():
        try:return index==socket.if_nametoindex(STATION) and (Path('/sys/class/net')/STATION/'address').read_text().strip()==addr
        except OSError:return False
    try:
        phy=(Path('/sys/class/net')/iface/'phy80211/name').read_text().strip()
        if not re.fullmatch(r'phy[0-9]+',phy):raise ValueError('Invalid configured Wi-Fi radio')
        run('/usr/bin/iw','phy',phy,'interface','add',STATION,'type','managed','addr',addr)
        index=socket.if_nametoindex(STATION)
        if not ours():raise RuntimeError('The new station changed')
        run('/usr/bin/udevadm','settle','--timeout=3')
        until=time.monotonic()+3
        while time.monotonic()<until:
            with contextlib.suppress(sp.SubprocessError):
                if run('/usr/bin/nmcli','-g','GENERAL.NM-MANAGED','device','show',STATION)=='no':break
            time.sleep(.15)
        else:raise RuntimeError('NetworkManager did not reserve the dedicated station')
        ctrl=Path(tmp)/'ctrl';config=Path(tmp)/'station.conf'
        # wpa_supplicant accepts the 256-bit WPA2 key. Keep secrets out of argv and logs.
        psk=hashlib.pbkdf2_hmac('sha1',password.encode(),ssid.encode(),4096,32).hex()
        config.write_text(f'ctrl_interface={ctrl}\np2p_disabled=1\nupdate_config=0\nnetwork={{\nssid={ssid.encode().hex()}\npsk={psk}\nkey_mgmt=WPA-PSK\nproto=RSN\npairwise=CCMP\n}}\n');config.chmod(0o600)
        child=sp.Popen(['/usr/bin/wpa_supplicant','-i',STATION,'-D','nl80211','-c',str(config)],stdout=sp.DEVNULL,stderr=sp.DEVNULL)
        def associated():
            try:
                rows=dict(s.split('=',1) for s in run('/usr/bin/wpa_cli','-p',str(ctrl),'-i',STATION,'status').splitlines() if '=' in s)
                return rows.get('wpa_state')=='COMPLETED' and rows.get('ssid')==ssid
            except (OSError,sp.SubprocessError):return False
        deadline=time.monotonic()+45
        while child.poll() is None and time.monotonic()<deadline and ours():
            if associated():break
            if select.select([client],[],[],.3)[0]:return
        else:raise RuntimeError('The dedicated station did not associate with the phone')
        if not clear_route():raise RuntimeError('The phone addresses overlap another connection')
        run('/usr/bin/arping','-D','-q','-I',STATION,'-c','2','-w','3',LOCAL)
        run('/usr/bin/ip','-4','address','add',LOCAL+'/32','dev',STATION)
        run('/usr/bin/ip','-4','route','add',OWNER+'/32','dev',STATION,'scope','link','src',LOCAL)
        client.sendall(b'READY\n')
        misses=0
        while child.poll() is None and ours() and not select.select([client],[],[],1)[0]:
            misses=0 if associated() else misses+1
            if misses>=5:break
    finally:
        if child is not None and child.poll() is None:
            child.terminate()
            try:child.wait(timeout=3)
            except sp.TimeoutExpired:child.kill();child.wait(timeout=3)
        if index is not None and ours():run('/usr/bin/iw','dev',STATION,'del')

def main():
    uid=int(sys.argv[1]);os.umask(0o077)
    if not 0<uid<2**31 or os.geteuid()!=0 or os.getenv('LISTEN_PID')!=str(os.getpid()) or os.getenv('LISTEN_FDS')!='1':raise SystemExit('Use the configured per-user socket')
    iface=Path('/etc/phonebridge-p2p/'+str(uid)+'.interface').read_text().strip()
    def stop(*unused):raise InterruptedError('Stopping dedicated station')
    signal.signal(signal.SIGTERM,stop)
    with socket.socket(fileno=3) as listener, listener.accept()[0] as client:
        _,peer,_=struct.unpack('3i',client.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))
        if peer!=uid:return
        try:
            with tempfile.TemporaryDirectory(dir='/run/phonebridge-client-'+str(uid)) as tmp:serve(client,iface,tmp)
        except (OSError,ValueError,RuntimeError,sp.SubprocessError) as error:
            # Never log network credentials or untrusted requests.
            print(str(error) if type(error) is RuntimeError else 'Phone-owned station unavailable ('+type(error).__name__+')',file=sys.stderr,flush=True)
            with contextlib.suppress(OSError):client.sendall(b'UNAVAILABLE\n')
if __name__=='__main__':main()
