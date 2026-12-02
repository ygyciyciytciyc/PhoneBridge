import asyncio
import hashlib
import json
from pathlib import Path
import ssl
import tempfile
import unittest
import uuid
from cryptography.hazmat.primitives import hashes,serialization
from cryptography.hazmat.primitives.asymmetric import ec
from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed
from bridge import Bridge,Store,b64,envelope,parse

class PeerTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.store=Store(Path(self.temp.name))
        self.bridge=Bridge(self.store,0,"127.0.0.1")
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);ctx.minimum_version=ssl.TLSVersion.TLSv1_3
        ctx.load_cert_chain(self.store.cert,self.store.key)
        self.server=await serve(self.bridge.handler,"127.0.0.1",0,ssl=ctx,compression=None)
        self.uri="wss://127.0.0.1:"+str(self.server.sockets[0].getsockname()[1])+"/bridge"
        self.tls=ssl.create_default_context(cafile=str(self.store.cert));self.tls.check_hostname=False
        self.key=ec.generate_private_key(ec.SECP256R1())
        self.pub=b64(self.key.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo))
    async def asyncTearDown(self):
        self.server.close();await self.server.wait_closed();self.store.db.close();self.temp.cleanup()
    async def handshake(self,token=None):
        ws=await connect(self.uri,ssl=self.tls,proxy=None)
        challenge=parse(await ws.recv())["payload"]["challenge"];desktop=self.store.get("id")
        text=f"PhoneBridge/1\n{desktop}\n{challenge}\n{self.pub}".encode()
        sig=b64(self.key.sign(text,ec.ECDSA(hashes.SHA256())))
        await ws.send(json.dumps(envelope("auth.proof",{"signature":sig,"publicKey":self.pub,"desktop":desktop,"invite":token})))
        try:self.assertEqual(parse(await ws.recv())["type"],"auth.ok")
        except Exception:await ws.close();raise
        return ws
    async def command(self,ws,kind,payload,ident=None):
        f=envelope(kind,payload,True)
        if ident:f["id"]=ident
        await ws.send(json.dumps(f))
        answer=parse(await ws.recv());self.assertEqual(answer["payload"]["ref"],f["id"]);return answer["payload"]["ok"]
    async def test_authenticated_reconnect_and_revoke(self):
        ws=await self.handshake(self.store.invitation())
        await ws.send(json.dumps(envelope("device.heartbeat",{"ping":"nonce"})))
        self.assertEqual(parse(await ws.recv())["payload"]["echo"],"nonce")
        await ws.close();await asyncio.sleep(.025)
        ws=await self.handshake();await ws.close();await asyncio.sleep(.025)
        self.store.revoke(self.pub)
        with self.assertRaises(ConnectionClosed):await self.handshake()
    async def test_unpaired_identity_and_expired_invitation(self):
        with self.assertRaises(ConnectionClosed):await self.handshake()
        token=self.store.invitation();self.store.invite_end=0
        with self.assertRaises(ConnectionClosed):await self.handshake(token)
        self.assertIsNone(self.bridge.ws)
    async def test_phone_revocation_is_acknowledged_before_transport_closes(self):
        ws=await self.handshake(self.store.invitation())
        self.assertTrue(await self.command(ws,"device.revoke",{}))
        await ws.wait_closed()
        with self.assertRaises(ConnectionClosed):await self.handshake()
    async def test_binary_cache_and_incremental_transactions(self):
        ws=await self.handshake(self.store.invitation())
        raw=b"synthetic ringtone bytes";sha=hashlib.sha256(raw).digest();h=b64(sha)
        offer={"hash":h,"size":len(raw),"kind":"ringtone"}
        self.assertTrue(await self.command(ws,"ringtone.file",offer))
        await ws.send(b"PB1"+sha+raw)
        self.assertTrue(await self.command(ws,"blob.commit",{"hash":h}))
        self.assertFalse(await self.command(ws,"ringtone.file",offer))
        tx=str(uuid.uuid4())
        for stage,extra in [("begin",{"full":True}),("rows",{"rows":[{"id":"sample","name":"Fixture","numbers":[]}]}),("commit",{})]:
            self.assertTrue(await self.command(ws,"contacts.snapshot",{"tx":tx,"stage":stage,**extra}))
        self.assertEqual(self.store.rows(self.pub,"contacts")[0]["name"],"Fixture")
        tx=str(uuid.uuid4())
        await self.command(ws,"contacts.updated",{"tx":tx,"stage":"begin","full":False})
        await self.command(ws,"contacts.deleted",{"tx":tx,"stage":"delete","ids":["sample"]})
        ident=str(uuid.uuid4()); payload={"tx":tx,"stage":"commit"}
        self.assertTrue(await self.command(ws,"contacts.updated",payload,ident))
        self.assertTrue(await self.command(ws,"contacts.updated",payload,ident))
        self.assertEqual(self.store.rows(self.pub,"contacts"),[])
        await ws.close()
    async def test_incomplete_snapshot_preserves_catalog(self):
        ws=await self.handshake(self.store.invitation());tx=str(uuid.uuid4())
        await self.command(ws,"history.snapshot",{"tx":tx,"stage":"begin","full":True})
        await self.command(ws,"history.snapshot",{"tx":tx,"stage":"rows","rows":[{"id":"test"}]})
        await ws.close();await asyncio.sleep(.025)
        self.assertEqual(self.store.rows(self.pub,"history"),[])
    async def test_wifi_cannot_answer_or_advertise_hfp(self):
        ws=await self.handshake(self.store.invitation())
        self.assertFalse(await self.bridge.action("call.answer",{"callId":"missing"}))
        self.assertFalse(self.bridge.desktop["hfp"]);await ws.close()
if __name__=="__main__":unittest.main()
