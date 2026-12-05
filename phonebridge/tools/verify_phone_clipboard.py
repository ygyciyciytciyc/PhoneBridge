#!/usr/bin/env python3
"""Test real OS clipboard selections over a single saved-phone Wi-Fi Direct session."""
import concurrent.futures
import re
import subprocess as sp
import time
import uuid

from galaxy_usb import usb_serial
from verify_background_files import APP, TEST, usb


def main():
    phones = usb()
    assert phones["s26"][0] == usb_serial()
    tag = "PBclip" + uuid.uuid4().hex[:12]

    def adb(role, *args):
        return ["adb", "-s", phones[role][0], *args]

    def instrument(role, case, args):
        cmd = adb(role, "shell", "am", "instrument", "-w", "-r", "-e", "class", case)
        for k, v in args.items():
            cmd.extend(["-e", k, v])
        return cmd + [phones[role][1] + ".test/androidx.test.runner.AndroidJUnitRunner"]

    def identity(role):
        out = sp.check_output(instrument(role, TEST + "#identifySavedPeerForHardwareTest", {"bgIdentity":"yes"}), text=True, timeout=45)
        return re.search(r"fixturePublicDigest=([A-Za-z0-9_-]{43})", out)[1]

    def logs(role):
        return sp.check_output(adb(role, "logcat", "-d", "-T", starts[role], "-s", "PBPeerClipboard:I", "PhoneBridgeFiles:I", "*:S"), text=True)

    starts = {role:sp.check_output(adb(role, "shell", "date", "+%m-%d\\ %H:%M:%S.000"), text=True).strip() for role in phones}
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        identities = dict(zip(phones, pool.map(identity, phones)))
        def run(role, peer):
            cmd = instrument(role, APP+".share.PhoneClipboardPeerTest#exchangeNativeClipboard",
                             {"clipRole":role, "clipTag":tag, "clipPeer":identities[peer]})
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
        results = {role:job.result() for role, job in (("s26",tx),("s24",rx))}
    proofs = {}
    failed = []
    for role, out in results.items():
        log = logs(role)
        if "OK (1 test)" not in out:
            failed.append(role+" "+out[-2500:])
        route = re.search(r"Personal Wi-Fi Direct role=(owner|client) interface=(p2p[-_\w]+)", log)
        if not route or route[1]!=("owner" if role=="s26" else "client"):
            failed.append(role+" missing expected Wi-Fi Direct role")
        else:
            print(role, *route.groups())
        for step, direction, kind, digest in re.findall(tag+r" "+role+r" PASS (\d) (source|received) (.*?) ([a-f0-9]{64})",log):
            proofs[step,direction] = (role,digest)
            print(role, step, direction, kind, digest)
    for step in map(str,range(8)):
        source = proofs.get((step,"source"))
        received = proofs.get((step,"received"))
        if not source or not received or source[0]==received[0] or source[1]!=received[1]:
            failed.append("Unconfirmed step "+step)
    if failed:
        raise RuntimeError("\n".join(failed))
    print("Both directions verified for text, HTML, PNG and two file references.")


if __name__ == "__main__":
    main()
