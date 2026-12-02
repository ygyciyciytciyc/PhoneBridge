#!/usr/bin/env python3
"""A 64 KiB Wi-Fi Direct transfer. Only 32 KiB of file contents may cross the internet."""
from verify_background_files import usb
from concurrent.futures import ThreadPoolExecutor
import argparse, re, subprocess as sp, time, uuid

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cellular",action="store_true",help="Wait for the operator to disable WLAN on the receiving S26")
    opt=parser.parse_args();d=usb();started={}
    def run(role,name,args,timeout):
        sn,p=d[role];cmd=["adb","-s",sn,"shell","am","instrument","-w","-r","-e","class","dev.localworkbench.phonebridge.share."+name]
        for k,v in args.items():cmd+=["-e",k,v]
        out=sp.check_output(cmd+[p+".test/androidx.test.runner.AndroidJUnitRunner"],text=True,timeout=timeout)
        if "OK (1 test)" not in out:raise RuntimeError(role+" "+out[-2600:])
        return out
    def identify(role):
        out=run(role,"BackgroundPhoneFileTest#identifySavedPeerForHardwareTest",{"bgIdentity":"yes"},30)
        return tuple(re.search(k+r"=([\w-]{43})",out)[1] for k in ("fixturePublicDigest","fixtureTlsPin"))
    def log(role):
        return sp.check_output(["adb","-s",d[role][0],"logcat","-d","-T",started[role],"-s","PBHandoffQA:I","PhoneBridgeFiles:I","*:S"],text=True)
    with ThreadPoolExecutor(2) as pool:
        ids=dict(zip(d,pool.map(identify,d)));fid=str(uuid.uuid4())
        for role,(sn,_) in d.items():started[role]=sp.check_output(["adb","-s",sn,"shell","date","+%m-%d\\ %H:%M:%S.000"],text=True).strip()
        def start(role):
            other="s26" if role=="s24" else "s24"
            run(role,"InternetHandoffTest#smallTransfer",{"fixtureRole":"send" if role=="s24" else "receive","fixtureId":fid,"fixturePeer":ids[other][0],"fixturePin":ids["s24"][1],"cellular":"yes" if opt.cellular else "no","bands":"1"},265)
        tx=pool.submit(start,"s24");time.sleep(1);rx=pool.submit(start,"s26");seen=set()
        try:
            while not(tx.done() and rx.done()):
                for role in d:
                    for line in log(role).splitlines():
                        content=line.partition("PBHandoffQA: ")[2] or (line.partition("PhoneBridgeFiles: ")[2] if "payload authorized on" in line else "")
                        if content and (role,content) not in seen:print(role,content,flush=True);seen.add((role,content))
                for f in (rx,tx):
                    if f.done():f.result()
                time.sleep(.8)
        finally:
            for role in d:
                for line in log(role).splitlines():
                    if "PASS " in line:print(role,line.partition("PASS ")[2],flush=True)
        tx.result();rx.result()
        if opt.cellular and "authorized on CELLULAR" not in log("s26"):raise RuntimeError("Failed to verify the cellular file transport")
if __name__=="__main__":main()
