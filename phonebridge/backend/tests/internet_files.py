"""Exercise both desktop roles with real DTLS/SCTP, a local drop and a fresh receiver resume cursor."""
from concurrent.futures import ThreadPoolExecutor
import hashlib, io, json, os, socket, struct, sys, tempfile, threading, unittest
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
from file_rtc import Peer
from file_web import Handoff, Stopped, consent, settings
from receive_share import DirectStream,LinkLost,frame,negotiate,put_header,read_exact,read_header,save_stream,save_resumable,send_upload

class Cut:
    def __init__(self,s,drop):self.s=s;self.left=32768;self.drop=drop
    def read(self,n):
        if not self.left:self.drop();raise LinkLost("Fixture nearby link ended")
        b=self.s.read(min(n,self.left));self.left-=len(b);return b
    def __getattr__(self,v):return getattr(self.s,v)

class InternetFiles(unittest.TestCase):
    def exercise(self,upload):
        with tempfile.TemporaryDirectory() as tmp,patch.dict(os.environ,{"XDG_CONFIG_HOME":tmp}):
            root=Path(tmp);src=root/"file.bin";data=os.urandom(640000);src.write_bytes(data)
            rows=[dict(name=src.name,size=len(data),hash=hashlib.sha256(data).hexdigest(),mime="application/octet-stream")]
            g=dict(id="fixture",version=3,token="fixture",pin="pair identity")
            dest=root/"Downloads/PhoneBridge";dest.mkdir(parents=True)
            a,b=socket.socketpair();a.settimeout(35);b.settimeout(35)
            def drop():
                for v in (a,b):
                    try:v.shutdown(socket.SHUT_RDWR)
                    except OSError:pass
            def web(tx):
                return Handoff(g,tx,drop,"p2p-test",route=lambda:("fixture","127.0.0.1",False),
                    peer_factory=lambda *args:Peer(*args,servers=()),inform=lambda _:None)
            tx=web(True);rx=web(False);resume=[]
            def receiver():
                with b.makefile("rwb",buffering=0) as f:
                    s=DirectStream(f)
                    if not upload:return save_stream(s,dest,g,handoff=rx)
                    self.assertEqual(struct.unpack("!I",read_exact(s,4))[0],0x50425533);self.assertEqual(read_header(s),b"fixture")
                    self.assertEqual(json.loads(read_header(s)),rows)
                    c=Cut(s,drop)
                    try:save_resumable(c,dest,g,rows,len(data),None,lambda:negotiate(rx,s))
                    except LinkLost:pass
                    else:self.fail("Nearby transport was not interrupted")
                    self.assertTrue(rx.armed)
                    def online(pipe):
                        self.assertEqual(json.loads(read_header(pipe)),rows);return save_resumable(pipe,dest,g,rows,len(data),None)
                    return rx.resume(online)
            def sender():
                with a.makefile("rwb",buffering=0) as f:
                    s=DirectStream(f)
                    if upload:return send_upload(s,dict(g,localFiles=rows,localUpload=[str(src)]),None,tx)
                    self.assertEqual(struct.unpack("!I",read_exact(s,4))[0],0x50424633);self.assertEqual(read_header(s),b"fixture")
                    put_header(s,json.dumps(rows).encode());self.assertEqual(json.loads(read_header(s))[0]["offset"],0)
                    negotiate(tx,s);self.assertTrue(tx.armed);s.write(data[:32768]);s.flush()
                    # Half-close to let the receiver persist all bytes before its EOF.
                    a.shutdown(socket.SHUT_WR)
                    def online(pipe):
                        put_header(pipe,json.dumps(rows).encode());plan=json.loads(read_header(pipe));resume.append(plan[0]["offset"])
                        pipe.write(data[plan[0]["offset"]:]);self.assertEqual(read_header(pipe),b"saved/fixture");return {"saved":1}
                    return tx.resume(online)
            try:
                with ThreadPoolExecutor(2) as pool:
                    r=pool.submit(receiver);s=pool.submit(sender)
                    self.assertEqual(r.result(80)["reused"],32768);self.assertEqual(s.result(10)["saved"],1)
                if not upload:self.assertEqual(resume,[32768])
                self.assertEqual((dest.parent/src.name).read_bytes(),data)
            finally:tx.close();rx.close();a.close();b.close()
    def test_linux_sends(self):self.exercise(True)
    def test_linux_receives(self):self.exercise(False)
    def test_metered_consent(self):
        from types import SimpleNamespace
        with tempfile.TemporaryDirectory() as tmp,patch.dict(os.environ,{"XDG_CONFIG_HOME":tmp}):
            self.assertEqual(settings(),(True,"ask"))
            with patch("file_web.sp.run",return_value=SimpleNamespace(stdout="",returncode=1)):self.assertRaises(Stopped,consent,False,True)
            with patch("file_web.sp.run",return_value=SimpleNamespace(stdout="",returncode=0)):self.assertTrue(consent(False,True))
            self.assertEqual(settings(),(True,"ask"))
            with patch("file_web.sp.run",return_value=SimpleNamespace(stdout="Always continue\n",returncode=1)):self.assertTrue(consent(False,True))
            self.assertEqual(settings(),(True,"always"))
            from file_web import settings_path
            for value in (dict(enabled=True,mobile="block"),dict(enabled=False,mobile="always")):
                settings_path().write_text(json.dumps(value));self.assertRaises(Stopped,consent,True,True)
if __name__=="__main__":unittest.main()
