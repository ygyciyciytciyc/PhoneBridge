"""Check the real desktop receiving and publication code with private in-memory streams."""
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import uuid

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
from receive_share import frame, pull, receive, save_stream

class Duplex:
    def __init__(self,body):
        self.input=io.BytesIO(body)
        self.output=io.BytesIO()
    def read(self,n):return self.input.read(n)
    def write(self,data):return self.output.write(data)
    def flush(self):pass

def metadata(name,data):
    return {"name":name,"size":len(data),"hash":hashlib.sha256(data).hexdigest(),"mime":"application/octet-stream"}

class FileTests(unittest.TestCase):
    def send(self,dest,rows,body):
        stream=Duplex(frame(json.dumps(rows).encode())+body)
        result=save_stream(stream,dest,{"token":"test-only","id":"fixture"})
        self.assertTrue(stream.output.getvalue().endswith(frame(b"saved/fixture")))
        return result

    def test_connected_offer_uses_the_call_group_without_switching_radios(self):
        grant = {"id": str(uuid.uuid4()), "ssid": "DIRECT-xy-PB01234567", "psk": "p"*32, "port": 43891,
                 "pin": "i"*43, "token": "t"*43, "interface": "p2p-wlan0-1", "pairedClient": "10.77.42.2"}
        with tempfile.TemporaryDirectory() as home:
            def cli(*args, **kwargs):
                if args == ("xdg-user-dir", "DOWNLOAD"):
                    return home
                if args == ("iw", "dev", grant["interface"], "info"):
                    return "\ttype P2P-GO\n"
                self.fail(f"Connected transfer attempted an unexpected system operation: {args}")
            with patch("receive_share.cli", side_effect=cli), patch("receive_share.pull") as transfer:
                self.assertEqual(receive(grant), transfer.return_value)
                transfer.assert_called_once_with(grant, grant["interface"], Path(home)/"PhoneBridge", paired_client="10.77.42.2")

    def test_connected_offer_rejects_an_address_outside_the_paired_group(self):
        addresses = [{"addr_info": [{"local": "10.77.42.1", "prefixlen": 29, "scope": "global"}]}]
        with patch("receive_share.cli", return_value=json.dumps(addresses)):
            for peer in ("10.77.42.1", "10.77.42.7", "192.168.49.1"):
                with self.subTest(peer=peer), self.assertRaisesRegex(ValueError, "outside the desktop call group"):
                    pull({}, "p2p-wlan0-1", None, paired_client=peer)

    def test_batch_empty_file_and_collision(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest=Path(tmp)/"PhoneBridge"
            dest.mkdir()
            (dest/"sample.bin").write_bytes(b"untouched")
            payload=bytes(range(256))*1601
            result=self.send(dest,[metadata("../sample.bin",payload), metadata("empty",b"")],payload)
            self.assertEqual(result,{"bytes":len(payload),"saved":2})
            self.assertEqual((dest/"sample (1).bin").read_bytes(),payload)
            self.assertEqual((dest/"empty").read_bytes(),b"")
            self.assertEqual((dest/"sample.bin").read_bytes(),b"untouched")

    def test_corruption_and_truncation_do_not_publish_any_files(self):
        for invalid in [b"hi",b"xx",b"",b"x"]:
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as tmp:
                dest=Path(tmp)
                with self.assertRaises(ValueError):
                    self.send(dest,[metadata("first",b"1"),metadata("second",b"ok")],b"1"+invalid)
                self.assertEqual(list(dest.iterdir()),[])

    def test_invalid_claims_create_no_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest=Path(tmp)
            for size in [-1,8*1024**3+1,True]:
                with self.assertRaises(ValueError):self.send(dest,[dict(metadata("test",b""),size=size)],b"")
            self.assertEqual(list(dest.iterdir()),[])

if __name__=="__main__":unittest.main()
