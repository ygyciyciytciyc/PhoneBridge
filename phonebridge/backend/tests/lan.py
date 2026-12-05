"""Real loopback TLS and IPC with a synthetic Android identity, private disk and no hardware."""

import asyncio
import base64
import hashlib
import json
import sqlite3
import ssl
import sys
import tempfile
import time
import uuid
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from websockets.asyncio.client import connect
from websockets.exceptions import InvalidStatus

EXE = Path(sys.argv[1]).resolve()


def b64(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def frame(kind, payload=None, ack=False):
    return {
        "v": 1,
        "id": str(uuid.uuid4()),
        "ts": int(time.time() * 1000),
        "type": kind,
        "payload": payload or {},
        "ack": ack,
    }


class Lab:
    def __init__(self, base):
        self.base = Path(base)
        self.socket = self.base / "run/control.sock"
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.discovery_keys = {}
        self.ssl = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        self.ssl.check_hostname = False
        self.ssl.verify_mode = ssl.CERT_NONE
        self.ssl.minimum_version = ssl.TLSVersion.TLSv1_3
        self.log = (self.base / "daemon.log").open("a")

    async def start(self):
        self.proc = await asyncio.create_subprocess_exec(
            str(EXE),
            "--isolated",
            "--state-dir",
            str(self.base / "state"),
            "--runtime-dir",
            str(self.base / "run"),
            "--port",
            "0",
            stdout=self.log,
            stderr=self.log,
        )
        for _ in range(120):
            try:
                status = await self.local("status")
                assert status["isolated"] and not status["hfp"]
                self.url = f"wss://127.0.0.1:{status['port']}/bridge"
                return
            except (OSError, ValueError):
                if self.proc.returncode is not None:
                    break
                await asyncio.sleep(0.035)
        raise RuntimeError((self.base / "daemon.log").read_text())

    async def stop(self):
        if self.proc.returncode is None:
            self.proc.terminate()
        assert await asyncio.wait_for(self.proc.wait(), 4) == 0, "Daemon did not exit cleanly"

    async def local(self, op, p=None, **extra):
        r, w = await asyncio.open_unix_connection(str(self.socket))
        w.write((json.dumps({"op": op, "payload": p or {}, **extra}) + "\n").encode())
        try:
            return json.loads(await asyncio.wait_for(r.readline(), 8))
        finally:
            w.close()
            await w.wait_closed()

    async def watch(self):
        r, w = await asyncio.open_unix_connection(str(self.socket))
        w.write(b'{"op":"subscribe","role":"widget"}\n')
        await w.drain()
        return r, w

    async def attach(self, invite="", key=None, success=True):
        ws = await connect(self.url, ssl=self.ssl, proxy=None)
        challenge = json.loads(await ws.recv())["payload"]
        key = key or self.key
        public = b64(
            key.public_key().public_bytes(
                serialization.Encoding.DER,
                serialization.PublicFormat.SubjectPublicKeyInfo,
            )
        )
        proof = (
            "\n".join(
                ("PhoneBridge/1", challenge["desktop"], challenge["challenge"], public)
            )
        ).encode()
        sig = b64(key.sign(proof, ec.ECDSA(hashes.SHA256())))
        await ws.send(
            json.dumps(
                frame(
                    "auth.proof",
                    {
                        "publicKey": public,
                        "desktop": challenge["desktop"],
                        "invite": invite,
                        "signature": sig,
                    },
                )
            )
        )
        if not success:
            await asyncio.wait_for(ws.wait_closed(), 3)
            assert ws.close_code == 1008
            return
        authenticated = json.loads(await ws.recv())
        assert authenticated["type"] == "auth.ok"
        seed = authenticated["payload"]["shareDiscoveryKey"]
        assert len(base64.urlsafe_b64decode(seed + "=")) == 32
        assert self.discovery_keys.setdefault(public, seed) == seed
        self.ws = ws
        return ws

    async def packet(self, kind, payload, custom=None):
        f = custom or frame(kind, payload, True)
        await self.ws.send(json.dumps(f))
        while True:
            msg = json.loads(await asyncio.wait_for(self.ws.recv(), 4))
            if msg["type"] == "ack" and msg["payload"]["ref"] == f["id"]:
                return msg["payload"]["ok"]

    async def event(self, r, kind, predicate=lambda d: True):
        while line := await asyncio.wait_for(r.readline(), 3):
            msg = json.loads(line)
            if msg["event"] == kind and predicate(msg["data"]):
                return msg["data"]
        raise AssertionError("subscription ended")

    async def command(self, op, p, ok=True, **extra):
        task = asyncio.create_task(self.local("action", p, type=op, **extra))
        while True:
            f = json.loads(await asyncio.wait_for(self.ws.recv(), 3))
            if f["type"] == op:
                assert f["payload"] == p
                await self.ws.send(json.dumps(frame("ack", {"ref": f["id"], "ok": ok})))
                return await task


async def run():
    with tempfile.TemporaryDirectory(prefix="phonebridge-test-") as tmp:
        lab = Lab(tmp)
        await lab.start()
        try:
            assert (lab.socket.stat().st_mode & 0o077) == 0
            invite = parse_qs(urlparse((await lab.local("invite"))["url"]).query)
            cert = x509.load_pem_x509_certificate(
                (lab.base / "state/identity.pem").read_bytes()
            )
            assert invite["pin"][0] == b64(
                hashlib.sha256(
                    cert.public_key().public_bytes(
                        serialization.Encoding.DER,
                        serialization.PublicFormat.SubjectPublicKeyInfo,
                    )
                ).digest()
            )
            await lab.attach("", ec.generate_private_key(ec.SECP256R1()), False)
            await lab.attach(invite["key"][0])
            # Only synthetic text reaches the isolated in-memory clipboard.
            session = str(uuid.uuid4())
            status = await lab.local("clipboard.status")
            assert not status["allowed"] and not status["sync"] and status["retentionMinutes"] == 1440
            listed=(await lab.local("clipboard.history",{"search":"unused"}))["devices"]
            chosen=next(d["id"] for d in listed if d["connected"])
            assert not (await lab.local("clipboard.allow", {"device":123,"enabled":True}))["ok"]
            assert not (await lab.local("clipboard.allow", {"device":"unknown","enabled":True}))["ok"]
            assert (await lab.local("clipboard.allow", {"device":chosen,"enabled":False}))["ok"]
            assert not await lab.packet("clipboard.put", {"text": "fixture"})
            assert (await lab.local("clipboard.allow", {"enabled": True}))["ok"]
            assert await lab.packet("clipboard.sync", {"session": session})
            assert not (await lab.local("clipboard.status"))["sync"]
            assert not await lab.packet("clipboard.ready", {"session": str(uuid.uuid4())})
            assert await lab.packet("clipboard.ready", {"session": session, "initial": "phone fixture on return"})
            assert (await lab.local("clipboard.status"))["sync"]
            assert not await lab.packet("clipboard.put", {"text": "fixture", "session": str(uuid.uuid4())})
            assert not await lab.packet("clipboard.put", {"text": "é" * 12289, "session": session})
            assert await lab.packet("clipboard.put", {"text": "PhoneBridge fixture Ω", "session": session})
            pending = asyncio.create_task(lab.local("clipboard.push"))
            while True:
                outbound = json.loads(await asyncio.wait_for(lab.ws.recv(), 3))
                if outbound["type"] == "clipboard.receive":
                    assert outbound["payload"] == {"session": session, "text": "PhoneBridge fixture Ω"}
                    await lab.ws.send(json.dumps(frame("ack", {"ref": outbound["id"], "ok": True})))
                    break
            assert (await pending)["ok"]
            assert await lab.packet("clipboard.end", {"session": session})
            assert await lab.packet("clipboard.sync", {"session": session, "rich": True})
            rich = {"text":"Generated HTML", "html":"<b>Generated HTML</b>"}
            assert await lab.packet("clipboard.ready", {"session":session, "initialClip":rich})
            rows = (await lab.local("clipboard.history", {"search":"generated html"}))["rows"]
            assert len(rows) == 1 and rows[0]["format"] == "Formatted text"
            item = rows[0]["id"]
            assert (await lab.local("clipboard.edit", {"id":item,"pinned":True}))["ok"]
            assert (await lab.local("clipboard.edit", {"id":item,"minutes":0}))["ok"]
            assert (await lab.local("clipboard.retention", {"minutes":60}))["ok"]
            assert await lab.packet("clipboard.put", {"session":session,"clip":rich})
            rows = (await lab.local("clipboard.history", {"search":"Generated HTML"}))["rows"]
            assert len(rows) == 1 and rows[0]["pinned"] and rows[0]["expires"] == 0
            data = base64.b64encode(bytes(range(256))*2500).decode()
            file = {"name":"fixture.bin","mime":"application/octet-stream","data":data}
            assert not await lab.packet("clipboard.put", {"session":session,"clip":{"files":[dict(file,name="../fixture.bin")]}})
            assert await lab.packet("clipboard.put", {"session":session,"clip":{"files":[file]}})
            pending = asyncio.create_task(lab.local("clipboard.push"))
            while True:
                outbound = json.loads(await asyncio.wait_for(lab.ws.recv(),4))
                if outbound["type"] == "clipboard.receive":
                    assert outbound["payload"]["clip"]["files"] == [file]
                    await lab.ws.send(json.dumps(frame("ack", {"ref":outbound["id"],"ok":True})))
                    break
            assert (await pending)["ok"]
            assert await lab.packet("clipboard.put", {"session":session,"text":"Timer fixture"})
            timed=(await lab.local("clipboard.history",{"search":"Timer fixture"}))["rows"][0]["id"]
            with sqlite3.connect(lab.base/"state/bridge.sqlite") as db:
                db.execute("UPDATE clipboard_entry SET expires=? WHERE id=?", (int(time.time()*1000)+650,timed))
            assert (await lab.local("clipboard.edit",{"id":timed,"pinned":True}))["ok"]
            revision=(await lab.local("clipboard.status"))["revision"]
            async with asyncio.timeout(4):
                while (await lab.local("clipboard.status"))["revision"]==revision: await asyncio.sleep(.05)
            assert not (await lab.local("clipboard.copy",{"id":timed}))["ok"]
            assert not (await lab.local("clipboard.capture"))["ok"]
            assert (await lab.local("clipboard.edit", {"id":item,"remove":True}))["ok"]
            assert not (await lab.local("clipboard.history", {"search":"Generated HTML"}))["rows"]
            assert (await lab.local("clipboard.allow", {"enabled": False}))["ok"]
            assert not await lab.packet("clipboard.put", {"text": "fixture", "session": session})
            assert not (await lab.local("clipboard.push"))["ok"]
            print("PASS opt-in bidirectional clipboard, explicit peer session, size and revocation", flush=True)
            assert await lab.packet("device.heartbeat", {"ping": 12})
            assert (await lab.local("status"))["heartbeatAgeMs"] < 500
            assert (await lab.command("device.dialer.probe", {}))["ok"]
            assert "url" not in await lab.local("dialer.invite")
            try:
                async with connect(lab.url.replace("/bridge", "/dialer"), ssl=lab.ssl, proxy=None):
                    raise AssertionError("Unexpected direct dialer listener")
            except InvalidStatus as rejected:
                assert rejected.response.status_code == 404
            print(
                "PASS TLS 1.3, pinned SPKI, one-time identity pairing, same-user IPC and heartbeat",
                flush=True,
            )
            async with connect(
                lab.url, ssl=lab.ssl, proxy=None, origin="https://invalid.example"
            ) as browser:
                await browser.wait_closed()
                assert browser.close_code == 1008
            call = {
                "id": "test-call",
                "provider": "cellular",
                "protected": False,
                "direction": "incoming",
                "state": "INCOMING",
                "number": "+12025550183",
                "capabilities": ["answer", "reject", "hangup"],
                "createdAt": int(time.time() * 1000),
            }
            w, peer = await lab.watch()
            await lab.event(w, "state")
            received = time.perf_counter()
            assert await lab.packet("call.incoming", call)
            assert (await lab.event(w, "state", lambda data: bool(data.get("calls"))))[
                "calls"
            ] == [call]
            print(
                f"Fixture incoming event to widget snapshot: {(time.perf_counter() - received) * 1000:.2f} ms",
                flush=True,
            )
            pending = asyncio.create_task(
                lab.packet("call.present", {"callId": call["id"]})
            )
            await lab.event(w, "present")
            assert (await lab.local("presented", {"callId": call["id"]}))[
                "ok"
            ] and await pending
            peer.close()
            await peer.wait_closed()
            await asyncio.sleep(0.07)
            assert not await lab.packet("call.present", {"callId": call["id"]})
            w, peer = await lab.watch()
            assert (await lab.event(w, "state"))["calls"] == [call]
            for op in ("call.answer", "call.reject"):
                assert (await lab.command(op, {"callId": call["id"]}))["ok"]
            assert await lab.packet("call.connected", {**call, "state": "ACTIVE"})
            assert (await lab.command("call.hangup", {"callId": call["id"]}))["ok"]
            assert await lab.packet("call.ended", {**call, "state": "DISCONNECTED"})
            assert await lab.packet("call.updated", call)
            assert (await lab.local("backend.get_state"))["calls"] == []
            assert not (await lab.local("call.answer", {"callId": call["id"]}))["ok"]
            print(
                "PASS incoming, presentation acknowledgement, UI restart, answer, reject, active, end and stale event suppression (fixture)",
                flush=True,
            )
            dial = {"number": "+12025550183", "video": False}
            cmdid = str(uuid.uuid4())
            assert (await lab.command("call.dial", dial, id=cmdid))["ok"]
            assert (await lab.local("action", dial, type="call.dial", id=cmdid))["ok"]
            assert not (
                await lab.local("action", dial, type="call.dial", id=str(uuid.uuid4()))
            )["ok"]
            assert (
                await lab.local(
                    "settings.set", {"gain": 0.75, "noiseSuppression": False}
                )
            )["ok"]
            tx = str(uuid.uuid4())
            row = {"id": "fixture", "name": "Fixture"}
            for topic in ("contacts.snapshot", "history.snapshot", "ringtone.metadata"):
                for p in (
                    {"stage": "begin", "full": True},
                    {"stage": "rows", "rows": [row]},
                    {"stage": "commit"},
                ):
                    assert await lab.packet(topic, {"tx": tx, **p})
            assert (await lab.local("directory"))["contacts"] == [row]
            data = b"synthetic-ringtone-bytes"
            h = hashlib.sha256(data).digest()
            assert await lab.packet(
                "blob.offer", {"kind": "ringtone", "size": len(data), "hash": b64(h)}
            )
            await lab.ws.send(b"PB1" + h + data)
            assert await lab.packet("blob.commit", {"hash": b64(h)})
            assert await lab.packet("blob.check", {"hash": b64(h)})
            assert not await lab.packet(
                "blob.offer", {"kind": "ringtone", "size": len(data), "hash": b64(h)}
            )
            tx = str(uuid.uuid4())
            assert await lab.packet(
                "contacts.deleted", {"tx": tx, "stage": "begin", "full": False}
            )
            assert await lab.packet(
                "contacts.deleted", {"tx": tx, "stage": "delete", "ids": ["fixture"]}
            )
            assert await lab.packet("contacts.deleted", {"tx": tx, "stage": "commit"})
            assert (await lab.local("directory"))["contacts"] == []
            print(
                "PASS command deduplication, Android snapshots, incremental deletion and hash-verified binary transfer",
                flush=True,
            )
            note = {"id": "test-notice", "title": "Fixture"}
            assert await lab.packet("notification.posted", note)
            assert (await lab.local("notices"))["notifications"] == [note]
            assert (
                await lab.command(
                    "notification.reply", {"id": "test-notice", "text": "fixture only"}
                )
            )["ok"]
            assert (
                await lab.command(
                    "notification.action", {"id": "test-notice", "index": 0}, False
                )
            )["ok"] is False
            assert await lab.packet("notification.removed", {"id": "test-notice"})
            assert not (await lab.local("notices"))["notifications"]
            print(
                "PASS notification actions, replies, unsupported operation and removal (fixture)",
                flush=True,
            )
            await lab.ws.close()
            # A running Quickshell bar keeps its subscription during a service restart.
            assert (await lab.local("status"))["widget"]
            await lab.stop()
            peer.close()
            await peer.wait_closed()
            await lab.start()
            await lab.attach()
            assert (await lab.local("settings.get"))["gain"] == 0.75 and (
                await lab.local("status")
            )["trusted"] == 1
            assert (await lab.local("action", dial, type="call.dial", id=cmdid))["ok"]
            history = (await lab.local("history.list"))["history"]
            assert {entry["id"] for entry in history} == {"fixture", call["id"]}
            assert (
                next(item for item in history if item["id"] == call["id"])["source"]
                == "desktop-observed"
            )
            remote = {
                "id": "android-11",
                "provider": "cellular",
                "at": call["createdAt"] + 2750,
                "type": "missed",
                "number": call["number"],
            }
            for payload in (
                {"stage": "begin", "full": False},
                {"stage": "rows", "rows": [remote]},
                {"stage": "commit"},
            ):
                assert await lab.packet("history.updated", {"tx": str(tx), **payload})
            history = (await lab.local("history.list"))["history"]
            assert {entry["id"] for entry in history} == {"fixture", "android-11"}
            assert (
                next(item for item in history if item["id"] == "android-11")["callId"]
                == call["id"]
            )
            for ident in ("fixture", "android-11"):
                assert (await lab.local("history.delete", {"id": ident}))["ok"]
            assert (await lab.local("history.list"))["history"] == []
            print(
                "PASS offline observed history, conservative Android log reconciliation and persistent local deletion",
                flush=True,
            )
            assert await lab.packet("device.heartbeat", {"ping": 50})
            await asyncio.wait_for(lab.ws.wait_closed(), 19)
            assert not (await lab.local("status"))["connected"]
            await lab.attach()
            assert (await lab.local("revoke"))["ok"]
            await lab.ws.wait_closed()
            await lab.attach(invite["key"][0], success=False)
            print(
                "PASS daemon restart, durable trust, persistent settings and command IDs, heartbeat expiry, revoke and expired invitation",
                flush=True,
            )
        finally:
            await lab.stop()
            lab.log.close()


if __name__ == "__main__":
    asyncio.run(run())
