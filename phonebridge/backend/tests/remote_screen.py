"""Two saved devices, two independent native window sockets, and session revocation."""
import asyncio
import json
import struct
import tempfile
from urllib.parse import urlparse, parse_qs

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from websockets.asyncio.client import connect
from lan import Lab, b64


async def projection(lab, key, name, allowed=True):
    ws = await connect(lab.url.replace("/bridge", "/screen"), ssl=lab.ssl, proxy=None)
    challenge = json.loads(await ws.recv())
    public = b64(key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo))
    message = "\n".join(("PhoneBridge/1", challenge["desktop"], challenge["challenge"], public)).encode()
    await ws.send(json.dumps({"op": "proof", "desktop": challenge["desktop"], "publicKey": public,
                              "signature": b64(key.sign(message, ec.ECDSA(hashes.SHA256()))), "name": name}))
    if allowed:
        assert json.loads(await ws.recv()) == {"op": "ready"}
    else:
        await asyncio.wait_for(ws.wait_closed(), 2)
    return ws


async def local(lab, op, **body):
    r, w = await asyncio.open_unix_connection(str(lab.socket.with_name("screens.sock")))
    w.write((json.dumps({"op": op, **body}) + "\n").encode())
    await w.drain()
    return r, w


async def phones(lab):
    r, w = await local(lab, "list")
    try:
        return {p["name"]: p for p in json.loads(await r.readline())["phones"]}
    finally:
        w.close()
        await w.wait_closed()


async def packet(reader):
    size, = struct.unpack(">I", await reader.readexactly(4))
    return await reader.readexactly(size)


async def check(lab):
    another = ec.generate_private_key(ec.SECP256R1())
    for identity in (lab.key, another):
        token = parse_qs(urlparse((await lab.local("invite"))["url"]).query)["key"][0]
        await (await lab.attach(token, key=identity)).close()
    await projection(lab, ec.generate_private_key(ec.SECP256R1()), "unknown", False)
    a = await projection(lab, lab.key, "Phone A")
    b = await projection(lab, another, "Phone B")
    await projection(lab, another, "duplicate", False)
    rows = await phones(lab)
    assert set(rows) == {"Phone A", "Phone B"}
    ar, aw = await local(lab, "attach", id=rows["Phone A"]["id"])
    br, bw = await local(lab, "attach", id=rows["Phone B"]["id"])
    for ws, reader, test in ((a, ar, True), (b, br, False)):
        assert json.loads(await ws.recv()) == {"op": "start"}
        await ws.send(json.dumps({"op": "info", "input": test, "epoch": 1, "width": 320, "height": 240}))
        assert (await packet(reader)).startswith(b'J{')
        await ws.send(b'Vbefore-key')
        await ws.send(b'Kkey')
        await ws.send(b'Vdelta')
        await ws.send(b'Atone')
        for expected in (b'Kkey', b'Vdelta', b'Atone'):
            assert await packet(reader) == expected
    assert all(p["open"] for p in (await phones(lab)).values())
    for writer in (aw, bw):
        writer.write(b'{"op":"text","epoch":1,"text":"fixture"}\n')
    assert json.loads(await a.recv())["text"] == "fixture"
    try:
        await asyncio.wait_for(b.recv(), .15)
        raise AssertionError("View-only window emitted input")
    except TimeoutError:
        pass
    # An already-open window is never rebound when the phone stops and grants a fresh share.
    await a.close()
    assert await ar.read() == b""
    replacement = await projection(lab, lab.key, "Phone A")
    assert (await phones(lab))["Phone A"]["id"] != rows["Phone A"]["id"]
    stale, old = await local(lab, "attach", id=rows["Phone A"]["id"])
    assert await stale.read() == b""
    old.close()
    bw.close()
    await b.wait_closed()
    assert "Phone B" not in await phones(lab)
    await replacement.close()
    replacement = await projection(lab, lab.key, "Same model")
    twin = await projection(lab, another, "Same model")
    matches = await phones(lab)
    assert len(matches) == 2 and all(name.startswith("Same model · ") for name in matches)
    assert all(p["model"] == "Same model" for p in matches.values())
    await twin.close()
    await lab.attach(key=lab.key)
    assert (await lab.local("revoke"))["ok"]
    await asyncio.wait_for(replacement.wait_closed(), 3)
    assert not await phones(lab)
    aw.close()
    print("Two independent windows, keyframe recovery, view-only input, revocation and stale sessions passed.")


async def main():
    with tempfile.TemporaryDirectory() as base:
        lab = Lab(base)
        await lab.start()
        try:
            await asyncio.wait_for(check(lab), 15)
        finally:
            await lab.stop()


if __name__ == "__main__":
    asyncio.run(main())
