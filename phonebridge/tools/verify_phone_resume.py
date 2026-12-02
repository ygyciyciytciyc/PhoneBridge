#!/usr/bin/env python3
"""Cut a real S24 FE → S26 stream, reconnect, then resend and require zero payload."""
from verify_background_files import usb
from concurrent.futures import ThreadPoolExecutor
import subprocess as sp,re,uuid,time
d=usb();test="dev.localworkbench.phonebridge.share."; key="PBResumeQA"
def instrument(role,name,args,timeout=180):
    sn,p=d[role];cmd=["adb","-s",sn,"shell","am","instrument","-w","-r","-e","class",test+name]
    for k,v in args.items():cmd += ["-e",k,v]
    s=sp.check_output(cmd+[p+".test/androidx.test.runner.AndroidJUnitRunner"],text=True,timeout=timeout)
    if "OK (1 test)" not in s:raise RuntimeError(role+" "+s[-1900:])
    return s
def identity(role):
    s=instrument(role,"BackgroundPhoneFileTest#identifySavedPeerForHardwareTest",{"bgIdentity":"yes"})
    return tuple(re.search(k+r"=([\w-]{43})",s)[1] for k in ("fixturePublicDigest","fixtureTlsPin"))
with ThreadPoolExecutor(max_workers=2) as pool:
    ids=dict(zip(d,pool.map(identity,d)));i=str(uuid.uuid4())
    def start(role):
        other="s26" if role=="s24" else "s24"
        instrument(role,"DirectResumeTest#interruptedResumeAndSkipOverWifiDirect",{"fixtureRole":"send" if role=="s24" else "receive","fixtureId":i,"fixturePeer":ids[other][0],"fixturePin":ids["s24"][1]})
    mark={s:sp.check_output(["adb","-s",v[0],"shell","date","+%m-%d\\ %H:%M:%S.000"],text=True).strip() for s,v in d.items()}
    tx=pool.submit(start,"s24");time.sleep(1.0);rx=pool.submit(start,"s26")
    for f in (rx,tx):f.result()
    for role,(sn,_) in d.items():
        lines=sp.check_output(["adb","-s",sn,"logcat","-d","-T",mark[role],"-s",key+":I","*:S"],text=True)
        for line in lines.splitlines():
            if "round=" in line:print(line[line.index("round="):])
