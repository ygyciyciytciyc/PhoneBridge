#!/usr/bin/env python3
"""Exercise all pairing codes on two real Android Keystores. A desktop QR decoder reads the pixels."""
import subprocess as sp
import tempfile
from pathlib import Path
from verify_background_files import usb
phones=usb()
test="dev.localworkbench.phonebridge.share.ReliableSharingTest#exchangeQrImage"
with tempfile.TemporaryDirectory() as td:
    saved={}
    for role,step,slot,inputs in (("s24","invite","a",()),("s26","reply","b",("a",)),("s24","finish","c",("a","b")),("s26","verify","",("a","b","c"))):
        serial,package=phones[role];adb=["adb","-s",serial]
        cmd=adb+["shell","am","instrument","-w","-r","-e","class",test,"-e","qrOp",step]
        for k in inputs:cmd.extend(["-e",k,saved[k]])
        result=sp.check_output(cmd+[package+".test/androidx.test.runner.AndroidJUnitRunner"],text=True,timeout=45)
        if "OK (1 test)" not in result:raise RuntimeError(step+" failed: "+result[-1100:])
        if slot:
            path=Path(td)/(slot+".png")
            with path.open("wb") as f:sp.run(adb+["exec-out","run-as",package,"cat","cache/fixture-pair-qr.png"],stdout=f,check=True)
            saved[slot]=sp.check_output(["zbarimg","--quiet","--raw",str(path)],text=True,stderr=sp.DEVNULL).strip()
            assert saved[slot].startswith("phonebridge:pair/1/")
        print(role,step,"QR pixels decoded" if slot else "key confirmation and rejection of changed challenge passed")
