"""Verified uploads, parallel streams, authenticated relay, cancellation and scoped sync."""
import hashlib
import io
import mimetypes
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import sys

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
from enhanced_files import Hub, sync_path


class Transfers(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name)
        self.downloads=self.root/"downloads"
        self.hub=Hub(self.root,self.downloads,lambda:{"a":("First phone","key-a"),"b":("Second phone","key-b")},lambda _:None)
        self.hub.poll("a",32)
        self.hub.poll("b",32)
        self.data=[b"",b"hello"*80000,b"more"*150000]
        self.files=[dict(name=f"synthetic-{i}.bin",mime="application/octet-stream",size=len(d),
                         hash=hashlib.sha256(d).hexdigest()) for i,d in enumerate(self.data)]

    def upload(self,target,sync=None,files=None):
        rows=files or self.files
        batch=self.hub.start("a",target,rows,sync=sync)["id"]
        def put(i):
            data=self.data[i]
            self.hub.put(batch,"a",i,len(data),io.BytesIO(data))
        with ThreadPoolExecutor(max_workers=4) as lanes:
            list(lanes.map(put,range(len(rows))))
        self.hub.commit(batch,"a")
        return batch

    def test_delivery_and_filename_collision(self):
        self.downloads.mkdir()
        (self.downloads/self.files[1]["name"]).write_bytes(b"keep")
        batch=self.upload("desktop")
        self.hub.commit(batch,"a")  # lost acknowledgment
        self.assertEqual(self.hub.status(batch,"a")["state"],"saved")
        self.assertEqual((self.downloads/"synthetic-1 (1).bin").read_bytes(),self.data[1])
        self.assertEqual((self.downloads/"synthetic-1.bin").read_bytes(),b"keep")

    def test_parallel_relay_requires_recipient_receipt(self):
        batch=self.upload("b")
        self.assertEqual(self.hub.poll("b",32)["offer"]["files"],self.files)
        self.assertIsNone(self.hub.poll("a",32)["offer"])
        self.assertEqual(self.hub.status(batch,"a")["state"],"pending")
        with self.assertRaises(ValueError):
            self.hub.stop(batch,"b",receipt=True)
        def get(i):
            received=io.BytesIO()
            self.hub.get(batch,"b",i,lambda size:self.assertEqual(size,len(self.data[i])),received)
            self.assertEqual(received.getvalue(),self.data[i])
        with ThreadPoolExecutor(max_workers=3) as lanes:
            list(lanes.map(get,range(3)))
        self.hub.commit(batch,"a")
        self.hub.stop(batch,"b",receipt=True)
        self.hub.stop(batch,"b",receipt=True)
        self.assertEqual(self.hub.status(batch,"a")["state"],"saved")
        self.assertFalse((self.root/batch).exists())

    def test_wrong_recipient_corruption_and_cancel(self):
        batch=self.hub.start("a","b",self.files)["id"]
        with self.assertRaises(ValueError):
            self.hub.put(batch,"b",0,0,io.BytesIO())
        with self.assertRaisesRegex(ValueError,"checksum"):
            self.hub.put(batch,"a",1,len(self.data[1]),io.BytesIO(b"x"*len(self.data[1])))
        with self.assertRaises(ValueError):
            self.hub.commit(batch,"a")
        self.hub.stop(batch,"a")
        self.assertFalse((self.root/batch).exists())
        self.assertIsNone(self.hub.poll("b",32)["offer"])

    def test_sync_updates_one_file_in_its_tree(self):
        tree="a"*64
        sync={"tree":tree,"paths":["work/empty.bin"]}
        self.upload("desktop",sync,self.files[:1])
        path=sync_path(self.downloads,"a",tree,"work/empty.bin")
        self.assertEqual(path.read_bytes(),b"")
        self.data[0]=b"updated"
        self.files[0].update(size=7,hash=hashlib.sha256(self.data[0]).hexdigest())
        self.upload("desktop",sync,self.files[:1])
        self.assertEqual(path.read_bytes(),b"updated")
        for bad in ["../outside","/absolute","work//empty",".","a\\b"]:
            with self.assertRaises(ValueError):sync_path(self.downloads,"a",tree,bad)

    def test_revoked_target_and_peer_file_limit(self):
        self.hub.poll("b",1)
        with self.assertRaises(ValueError):self.hub.start("a","b",self.files)
        with self.assertRaises(ValueError):self.hub.start("a","other",self.files)
        with self.assertRaises(ValueError):self.hub.start("a","a",self.files)


if __name__=="__main__":
    unittest.main()
