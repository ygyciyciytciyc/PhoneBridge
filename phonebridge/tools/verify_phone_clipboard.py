#!/usr/bin/env python3
"""Test real OS clipboard selections over a single saved-phone Wi-Fi Direct session."""
import argparse
import json
import concurrent.futures
import datetime
import re
import subprocess as sp
import time
import uuid
from pathlib import Path

from galaxy_usb import usb_serial
from verify_background_files import APP, TEST, usb


def adb(phones, role, *args):
    return ["adb", "-s", phones[role][0], *args]


def instrument(phones, role, case, args):
    cmd = adb(phones, role, "shell", "am", "instrument", "-w", "-r", "-e", "class", case)
    for k, v in args.items():
        cmd.extend(["-e", k, v])
    return cmd + [phones[role][1] + ".test/androidx.test.runner.AndroidJUnitRunner"]


def saved_identities(phones):
    def identity(role):
        out = sp.check_output(instrument(phones, role, TEST + "#identifySavedPeerForHardwareTest", {"bgIdentity":"yes"}), text=True, timeout=45)
        return re.search(r"fixturePublicDigest=([A-Za-z0-9_-]{43})", out)[1]

    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        return dict(zip(phones, pool.map(identity, phones)))


def exchange(phones, identities, verify_return):
    started_at = time.time()
    tag = "PBclip" + uuid.uuid4().hex[:12]

    def logs(role):
        return sp.check_output(adb(phones, role, "logcat", "-d", "-T", starts[role], "-s", "PBPeerClipboard:I", "PhoneBridgeFiles:I", "PhoneBridgeReturn:I", "*:S"), text=True)

    starts = {role:sp.check_output(adb(phones, role, "shell", "date", "+%m-%d\\ %H:%M:%S.000"), text=True).strip() for role in phones}
    route = None
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        def run(role, peer):
            cmd = instrument(phones, role, APP+".share.PhoneClipboardPeerTest#exchangeNativeClipboard",
                             {"clipRole":role, "clipTag":tag, "clipPeer":identities[peer],"verifyReturn":"yes" if verify_return else "no"})
            return sp.run(cmd, capture_output=True, text=True, timeout=320).stdout
        rx = pool.submit(run, "s24", "s26")
        deadline = time.monotonic()+65
        while not rx.done() and time.monotonic()<deadline:
            if tag+" s24 ready" in logs("s24"):
                break
            time.sleep(.5)
        else:
            raise RuntimeError("S24 did not become ready. "+rx.result()[-2100:])
        tx = pool.submit(run, "s26", "s24")
        if verify_return:
            end=time.monotonic()+270
            while not tx.done() and time.monotonic()<end:
                if tag+" s26 desktop-after" in logs("s26"):
                    route=json.loads(sp.check_output(["python3","-B",str(Path(__file__).resolve().parents[1]/"backend/tests/direct_status.py")],timeout=45))
                    assert route["freshDeviceStatusAcknowledged"] and route["galaxyIsP2pClient"]
                    break
                time.sleep(.4)
        results = {role:job.result() for role, job in (("s26",tx),("s24",rx))}
    proofs = {}
    failed = []
    if verify_return and not route:
        failed.append("The observer did not see an acknowledged desktop return")
    for role, out in results.items():
        log = logs(role)
        if "OK (1 test)" not in out:
            detail = re.search(r"INSTRUMENTATION_STATUS: stack=([^\n]+)",out)
            markers = [line.split(tag+" ",1)[1] for line in log.splitlines() if tag+" " in line]
            failed.append(f"{role} {detail[1] if detail else out[-400:]} · last marker {markers[-1:]}")
        if verify_return and role=="s26" and tag+" s26 desktop-after" in log:
            before=log.index(tag+" s26 desktop-before")
            after=log.index(tag+" s26 desktop-after",before)
            handoff=log[before:after]
            if "Saved phone acknowledged the direct clipboard invitation" in handoff:
                print("Saved-phone invitation acknowledged over authenticated Bluetooth")
            records=[line.split("PhoneBridgeReturn:")[-1].strip() for line in handoff.splitlines() if "PhoneBridgeReturn:" in line]
            print("Return steps:",records)
            expected=["Desktop reserved for radio handoff","Ready after peer group release","Requesting saved desktop group","Desktop authenticated after radio handoff"]
            if records!=expected:failed.append("Expected exactly one automatic return request")
            else:
                year = datetime.date.today().year
                stamps = [datetime.datetime.fromisoformat(f"{year}-{line[:18]}") for line in handoff.splitlines() if "PhoneBridgeReturn:" in line]
                print(f"Group release to desktop authentication: {(stamps[3]-stamps[1]).total_seconds():.1f} s")
        group = re.search(r"Personal Wi-Fi Direct role=(owner|client) interface=(p2p[-_\w]+)", log)
        if not group or group[1]!=("owner" if role=="s26" else "client"):
            failed.append(role+" missing expected Wi-Fi Direct role")
        else:
            print(role, *group.groups())
        for step, direction, kind, digest in re.findall(tag+r" "+role+r" PASS (\d) (source|received) (.*?) ([a-f0-9]{64})",log):
            proofs[step,direction] = (role,digest)
            print(role, step, direction, kind, digest)
    for step in map(str,range(8)):
        source = proofs.get((step,"source"))
        received = proofs.get((step,"received"))
        if not source or not received or source[0]==received[0] or source[1]!=received[1]:
            failed.append("Unconfirmed step "+step)
    if verify_return:
        journal = sp.check_output(["journalctl", "--user", "-u", "phonebridge.service", "--since",
                                   "@"+str(int(started_at)), "-o", "cat", "--no-pager"], text=True)
        attempts = journal.count("Starting reserved desktop return")
        print("Desktop Wi-Fi Direct activation requests:", attempts)
        if attempts != 1:
            failed.append("Expected exactly one reserved desktop activation")
    if failed:
        raise RuntimeError("\n".join(failed))
    print("Both directions verified for text, HTML, PNG and two file references.")


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--return-rounds", type=int, choices=range(1,11), metavar="1..10")
    n=parser.parse_args().return_rounds
    phones=usb()
    assert phones["s26"][0] == usb_serial()
    identities=saved_identities(phones)
    for index in range(n or 1):
        print("Clipboard handoff",index+1,flush=True)
        exchange(phones,identities,bool(n))
