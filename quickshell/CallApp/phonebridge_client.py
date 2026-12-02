#!/usr/bin/env python3
"""Same-user phone widget client. Pairing invitations stay in a private runtime directory."""
import argparse
import asyncio
import contextlib
import json
import os
from pathlib import Path
import re
import sys
import time
import uuid

def root():
    return Path(os.environ.get("XDG_RUNTIME_DIR",f"/run/user/{os.getuid()}"))/"phonebridge"

async def call(message):
    reader,writer=await asyncio.open_unix_connection(str(root()/"control.sock"),limit=32*1024*1024)
    try:
        writer.write((json.dumps(message)+"\n").encode());await writer.drain()
        return json.loads(await asyncio.wait_for(reader.readline(),15))
    finally:writer.close();await writer.wait_closed()

async def qr():
    content=(await call({"op":"invite"}))["url"]
    path=root()/"pair.png"
    proc=await asyncio.create_subprocess_exec("qrencode","-l","M","-s","5","-o",str(path),stdin=asyncio.subprocess.PIPE)
    await proc.communicate(content.encode())
    if proc.returncode:raise RuntimeError("Unable to create pairing QR")
    os.chmod(path,0o600)
    return {"path":str(path),"expires":int(time.time())+180}

def emit(data):print(json.dumps(data,separators=(",",":")),flush=True)

async def widget():
    async def watch():
        while True:
            try:
                reader,writer=await asyncio.open_unix_connection(str(root()/"control.sock"),limit=32*1024*1024)
                writer.write(b'{"op":"subscribe","role":"widget"}\n');await writer.drain()
                try:
                    previous=None
                    while line:=await reader.readline():
                        data=json.loads(line); emit(data)
                        state=data.get("event")=="state"
                        connected=bool(data.get("data",{}).get("connected")) if state else previous
                        if data.get("event")=="catalog" or (state and connected!=previous):
                            emit({"event":"directory","data":await call({"op":"directory"})})
                        previous=connected
                finally:writer.close();await writer.wait_closed()
            except (OSError,ValueError,TimeoutError):pass
            emit({"event":"state","data":{"connected":False,"calls":[],"notifications":[]}})
            await asyncio.sleep(2)
    w=asyncio.create_task(watch())
    try:
        while line:=await asyncio.to_thread(sys.stdin.readline):
            operation=""
            try:
                msg=json.loads(line)
                operation=str(msg.get("op",""))
                if msg.get("op")=="action":msg.setdefault("id",str(uuid.uuid4()))
                if msg.get("op")=="invite":emit({"event":"pairing","data":await qr()})
                else:
                    response=await call(msg)
                    if str(msg.get("op","")).startswith("pear."):
                        emit({"event":"pear","data":{"operation":msg["op"],**response}})
                    elif msg.get("op")!="presented":emit({"event":"result","data":{**response,"operation":operation}})
            except (OSError,ValueError,KeyError,TimeoutError):emit({"event":"result","data":{"ok":False,"operation":operation}})
    finally:w.cancel()

async def main():
    parser=argparse.ArgumentParser(description=__doc__)
    cmd=parser.add_subparsers(dest="op",required=True)
    for name in ("status","revoke","widget"):cmd.add_parser(name)
    invite=cmd.add_parser("invite");invite.add_argument("--text",action="store_true")
    bind=cmd.add_parser("bind");bind.add_argument("address")
    args=parser.parse_args();os.umask(0o077)
    if args.op=="widget":await widget()
    elif args.op=="invite":
        if args.text:print((await call({"op":"invite"}))["url"])
        else:print((await qr())["path"])
    elif args.op=="bind":emit(await call({"op":"bind","payload":{"address":args.address.upper()}}))
    else:emit(await call({"op":args.op}))

if __name__=="__main__":
    try:asyncio.run(main())
    except (OSError,TimeoutError) as e:sys.exit("PhoneBridge desktop service is unavailable.")
