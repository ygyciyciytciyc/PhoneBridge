"""Run opt-in two-phone instrumentation. USB forwards only identities and encrypted invitations."""
import argparse
import concurrent.futures
import re
import subprocess
import time

BASE = "dev.localworkbench.phonebridge"
APPS = {"companion": BASE, "share": BASE + ".share"}
DIRECTORY = "cache/qa-direct-location/"
NAMES = ("public", "offer", "answer")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("offer_device", help="USB serial of the sending phone")
    parser.add_argument("answer_device", help="USB serial of the receiving phone")
    parser.add_argument("--offer-app", choices=APPS, default="companion")
    parser.add_argument("--answer-app", choices=APPS, default="share")
    parser.add_argument("--test", choices=("location", "pin"), default="location")
    for role in ("offer", "answer"):
        parser.add_argument("--" + role + "-network", choices=("automatic", "cellular", "wifi"), default="automatic")
    args = parser.parse_args()
    send, receive = args.offer_device, args.answer_device
    packages = {send: APPS[args.offer_app], receive: APPS[args.answer_app]}
    inventory = subprocess.check_output(["adb", "devices", "-l"], text=True).splitlines()
    if send == receive or any(not any(line.split()[:2] == [s, "device"] and "usb:" in line for line in inventory) for s in packages):
        parser.error("Choose two distinct, authorized USB devices")
    def adb(s, *parts, check=True, data=None):
        return subprocess.run(["adb", "-s", s, *parts], input=data, capture_output=True, check=check, timeout=160)
    def command(s, role):
        target = BASE+".share."+("PersonalPinFlowTest" if args.test=="pin" else "PersonalPeerDeviceTest")
        net = args.offer_network if role=="offer" else args.answer_network
        result = adb(s, "shell", "am", "instrument", "-w", "-e", "class", target, "-e", "peerRole", role,
                     "-e", "network", net.upper(), packages[s]+".test/androidx.test.runner.AndroidJUnitRunner")
        if b"OK (1 test)" not in result.stdout:
            reason = next((line[:200] for line in result.stdout.decode(errors="replace").splitlines()
                           if line.startswith(("java.lang.", "kotlinx.coroutines.", "INSTRUMENTATION_RESULT:"))), "no successful result")
            raise RuntimeError(role+" handset: "+reason)
    for s in packages:
        adb(s, "shell", "run-as", packages[s], "mkdir", "-p", DIRECTORY)
        for n in NAMES:
            for ext in (".in",".out",".tmp"):
                adb(s, "shell", "run-as", packages[s], "rm", "-f", DIRECTORY+n+ext)
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        jobs = [pool.submit(command, send, "offer"), pool.submit(command, receive, "answer")]
        def forward(s, d, name):
            deadline = time.monotonic()+92
            while time.monotonic()<deadline:
                a = adb(s, "exec-out", "run-as", packages[s], "cat", DIRECTORY+name+".out", check=False)
                data = a.stdout
                valid = (re.fullmatch(rb"[A-Za-z0-9_-]{80,160}", data) if name=="public" else
                         re.fullmatch(rb"phonebridge://location#[A-Za-z0-9_.-]{20,80000}",data))
                if a.returncode==0 and valid:
                    adb(d, "shell", "-T", "run-as", packages[d], "tee", DIRECTORY+name+".tmp", data=data)
                    adb(d, "shell", "run-as", packages[d], "mv", DIRECTORY+name+".tmp", DIRECTORY+name+".in")
                    return
                for job in jobs:
                    if job.done():job.result()
                time.sleep(.2)
            raise TimeoutError("Timed out forwarding "+name+" connection details")
        forward(send,receive,"public")
        forward(receive,send,"public")
        forward(send,receive,"offer")
        forward(receive,send,"answer")
        for job in jobs:job.result()
    print("Both phones verified "+args.test+" over the direct data connection.")

if __name__=="__main__":
    main()
