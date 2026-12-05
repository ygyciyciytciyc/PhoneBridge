#!/usr/bin/env python3
"""Send generated files through the S24 FE Share launcher to the saved S26, without USB data forwarding."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import re
import subprocess as sp
import time
import uuid
from verify_background_files import usb


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--count',type=int,default=100,choices=range(1,2049),metavar='1..2048')
    parser.add_argument('--transport',choices=('direct','bluetooth','nfc'),default='direct')
    parser.add_argument('--queued',action='store_true',help='Schedule the sender through the persistent transfer queue')
    parser.add_argument('--overnight',action='store_true',help='Use the background scheduler within a temporary local overnight window')
    opt=parser.parse_args()
    if opt.transport=='nfc' and opt.queued:parser.error('NFC needs both sharing screens in the foreground')
    if opt.overnight and not opt.queued:parser.error('--overnight requires --queued')
    phones=usb(); tag=str(uuid.uuid4()); prefix='dev.localworkbench.phonebridge.share.'
    def run(role,test,params):
        sn,pkg=phones[role];cmd=['adb','-s',sn,'shell','am','instrument','-w','-r','-e','class',prefix+test]
        for k,v in params.items():cmd+=['-e',k,str(v)]
        out=sp.check_output(cmd+[pkg+'.test/androidx.test.runner.AndroidJUnitRunner'],text=True,timeout=560)
        if 'OK (1 test)' not in out:raise RuntimeError(role+' '+out[-3200:])
        return out
    def identity(role):
        text=run(role,'BackgroundPhoneFileTest#identifySavedPeerForHardwareTest',{'bgIdentity':'yes'})
        return re.search(r'fixturePublicDigest=([\w-]{43})',text)[1]
    with ThreadPoolExecutor(2) as pool:
        identities=dict(zip(phones,pool.map(identity,phones)))
        def test(role,other):
            out=run(role,'BatchFileDeviceTest#savedPhonesDeliverTheWholeSelection',dict(batchRole='send' if role=='s24' else 'receive',batchCount=opt.count,
                batchId=tag,batchPeer=identities[other],batchTransport=opt.transport,batchQueued='yes' if opt.queued else 'no',batchOvernight='yes' if opt.overnight else 'no'))
            result=re.search(r'batchResult=([^\r\n]+)',out)[1];print(role,result,flush=True)
            return re.search(r'sha256=([0-9a-f]{64})',result)[1]
        rx=pool.submit(test,'s26','s24');deadline=time.monotonic()+55
        while time.monotonic()<deadline:
            if rx.done():rx.result();raise RuntimeError('Receiver stopped early')
            log=sp.check_output(['adb','-s',phones['s26'][0],'logcat','-b','main','-d','-s','PBBatchTest:I','*:S'],text=True)
            if 'Ready PB-batch-'+tag in log:break
            time.sleep(.25)
        else:raise RuntimeError('The fixture receiver did not become ready')
        tx=pool.submit(test,'s24','s26')
        if opt.transport=='nfc':
            while not tx.done():
                log=sp.check_output(['adb','-s',phones['s24'][0],'logcat','-b','main','-d','-s','PBBatchTest:I','*:S'],text=True)
                if 'NFC sender ready PB-batch-'+tag in log:
                    print('Both sharing screens are ready. Touch the backs of the phones together.',flush=True)
                    break
                time.sleep(.3)
        try:sent=tx.result()
        except Exception:
            sn,pkg=phones['s26']
            if not rx.done():sp.run(['adb','-s',sn,'shell','run-as',pkg,'touch','cache/PB-batch-'+tag+'.stop'],check=False)
            raise
        assert sent==rx.result()

if __name__=='__main__':main()
