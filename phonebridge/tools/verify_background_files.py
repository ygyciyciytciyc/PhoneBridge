#!/usr/bin/env python3
"""Verify one synthetic file between the two connected lab phones. Never changes system radio settings."""
import argparse
import concurrent.futures
import datetime
from pathlib import Path
import re
import subprocess as sp
import tempfile
import time

APP = "dev.localworkbench.phonebridge"
TEST = APP + ".share.BackgroundPhoneFileTest"

def usb():
    out = sp.check_output(["adb", "devices", "-l"], text=True)
    devices = {}
    for line in out.splitlines():
        if " usb:" not in line or not re.search(r"\sdevice\s", line):
            continue
        model = re.search(r"\bmodel:(\S+)", line)
        if model and model[1] in ("SM_S948B", "SM_S721B"):
            role = "s26" if model[1] == "SM_S948B" else "s24"
            if role in devices:
                raise RuntimeError("Disconnect the duplicate model before running this check")
            devices[role] = (line.split()[0], APP if role == "s26" else APP + ".share")
    if len(devices) != 2:
        raise RuntimeError("Connect and unlock both the S26 Ultra and S24 FE over USB")
    return devices

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--receiver", required=True, choices=["s24", "s26"])
    parser.add_argument("--biometric", action="store_true", help="Requires the user to verify on the receiver")
    parser.add_argument("--wifi-direct", action="store_true", help="Exercise the default group. This may interrupt browsing.")
    parser.add_argument("--bytes", type=int, default=416*1024+57, help="Actual synthetic payload bytes, up to 10 GB")
    options = parser.parse_args()
    if not 1 <= options.bytes <= 10_000_000_000: parser.error("Bytes must be in 1..10,000,000,000")
    phones = usb()
    receiver = options.receiver
    sender = "s24" if receiver == "s26" else "s26"
    tag = "PBbg" + datetime.datetime.now().strftime("%H%M%S%f")
    def cmd(role, *args):
        return ["adb", "-s", phones[role][0], *args]
    def instrument(role, name, args):
        command = cmd(role, "shell", "am", "instrument", "-w", "-r", "-e", "class", TEST + "#" + name)
        for k, v in args.items():
            command.extend(["-e", k, v])
        return command + [phones[role][1] + ".test/androidx.test.runner.AndroidJUnitRunner"]
    def identity(role):
        out = sp.check_output(instrument(role, "identifySavedPeerForHardwareTest", {"bgIdentity":"yes"}), text=True, timeout=30)
        return re.search(r"fixturePublicDigest=([A-Za-z0-9_-]{43})",out)[1]
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        identities = dict(zip(phones,pool.map(identity,phones)))
    def device_time(role):
        return sp.check_output(cmd(role,"shell","date","+%m-%d\\ %H:%M:%S.000"),text=True).strip()
    times = {role:device_time(role) for role in phones}
    with tempfile.TemporaryDirectory() as td:
        folder = Path(td)
        def start(role, other):
            args = {"bgRole":"receive" if role == receiver else "send", "bgPeer":identities[other],
                "bgRadio":"direct" if options.wifi_direct else "bluetooth", "bgTag":tag,
                "bgBytes":str(options.bytes), "bgBiometric":"user" if options.biometric else "off"}
            with (folder/role).open("w") as log:
                return sp.Popen(instrument(role,"savedPhonesTransferOutsideShare",args),stdout=log,stderr=log)
        rx = start(receiver,sender)
        deadline = time.monotonic() + 85
        while time.monotonic() < deadline and rx.poll() is None:
            logs = sp.check_output(cmd(receiver,"logcat","-d","-T",times[receiver],"-s","PhoneBridgeBGTest:I","*:S"),text=True)
            if "READY receiver background" in logs:
                break
            time.sleep(.5)
        else:
            raise RuntimeError("Receiver did not reach Home. Check its Nearby devices and notification permissions.")
        tx = start(sender,receiver)
        if options.biometric:
            print("Tap Verify on the receiver's transfer notification and use the enrolled biometric.",flush=True)
        print(f"Testing {options.bytes:,} bytes from {sender} to {receiver} using {'Wi-Fi Direct' if options.wifi_direct else 'Bluetooth'}.",flush=True)
        for process in (rx,tx):
            process.wait(timeout=3700 if options.bytes>10_000_000 else 210)
        hashes = set()
        for role in phones:
            if "OK (1 test)" not in (folder/role).read_text():
                raise RuntimeError("Transfer failed on " + role + ": " + (folder/role).read_text()[-2500:])
            logs = sp.check_output(cmd(role,"logcat","-d","-T",times[role],"-s","PhoneBridgeBGTest:I","*:S"),text=True)
            result = next(line.split("PhoneBridgeBGTest: ")[-1] for line in logs.splitlines() if "PASS " in line)
            if options.wifi_direct:
                radio=sp.check_output(cmd(role,"logcat","-d","-T",times[role],"-s","PhoneBridgeFiles:I","*:S"),text=True)
                match=re.search(r"file link method=Wi-Fi Direct role=(owner|client) interface=(p2p-[A-Za-z0-9_-]+)",radio)
                if not match or match[1]!=("owner" if role==sender else "client"):raise RuntimeError("Physical P2P interface and role were not confirmed")
                print(role,*match.groups())
            print(result); hashes.add(re.search(r"SHA256 ([0-9a-f]{64})", result)[1])
        if len(hashes)!=1: raise RuntimeError("Independent source and destination digests differ")

if __name__ == "__main__":
    main()
