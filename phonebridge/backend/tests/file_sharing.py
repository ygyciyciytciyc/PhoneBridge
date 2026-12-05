"""Check the real desktop receiving and publication code with private in-memory streams."""
import base64
import hashlib
import io
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import patch
import uuid

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
from receive_share import frame, pull, receive, save_stream, send_upload, read_header, CURSOR_BYTES, MANIFEST_BYTES, DEFAULT_FILES, MAX_FILES
from wifi_p2p import owner_credentials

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
    def test_large_batch_verified_for_each_file_and_resumed_without_payload(self):
        body=[f"data-{n}".encode() for n in range(1001)]
        rows=[metadata(f"synthetic-{n}.bin",data) for n,data in enumerate(body)]
        manifest=json.dumps(rows,ensure_ascii=False).encode()
        self.assertGreater(len(manifest),65536)
        grant=dict(token="fixture",id="batch",pin="fixture",version=2,localMaxFiles=1001)
        with tempfile.TemporaryDirectory() as tmp:
            dest=Path(tmp)/"PhoneBridge"
            for retry in (False,True):
                stream=Duplex(frame(manifest)+(b"" if retry else b"".join(body)))
                result=save_stream(stream,dest,grant)
                self.assertEqual((result["saved"],result["skipped"]),(1001,1001 if retry else 0))
                self.assertTrue(stream.output.getvalue().endswith(frame(b"saved/batch")))
            self.assertTrue(all((dest.parent/r["name"]).read_bytes()==b for r,b in zip(rows,body)))
            upload=dict(grant,localFiles=rows,localUpload=[str(dest.parent/r["name"]) for r in rows])
            plan=[dict(offset=r["size"],skip=True) for r in rows]
            stream=Duplex(frame(json.dumps(plan).encode())+frame(b"local")+frame(b"saved/batch"))
            self.assertEqual(send_upload(stream,upload,None,None)["skipped"],1001)
            stream.output.seek(4);self.assertEqual(read_header(stream.output),b"fixture")
            self.assertEqual(json.loads(read_header(stream.output,MANIFEST_BYTES)),rows)

    def test_local_count_and_header_limits_precede_file_creation(self):
        for config,count in [({},DEFAULT_FILES+1),({"localMaxFiles":2},3),({"localMaxFiles":MAX_FILES+1},1)]:
            with tempfile.TemporaryDirectory() as tmp:
                root=Path(tmp)/"uncreated"
                stream=Duplex(frame(json.dumps([metadata("file",b"")]*count).encode()))
                with self.assertRaises(ValueError):save_stream(stream,root,dict(token="fixture",id="batch",version=2,**config))
                self.assertFalse(root.exists())
                if count>1:self.assertTrue(stream.output.getvalue().endswith(frame(f"limit/{config.get('localMaxFiles',DEFAULT_FILES)}".encode())))
        import struct
        for limit in (65536,CURSOR_BYTES,MANIFEST_BYTES):
            with self.assertRaisesRegex(ValueError,"header size"):read_header(io.BytesIO(struct.pack("!I",limit+1)),limit)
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
                transfer.assert_called_once_with(grant, grant["interface"], Path(home)/"PhoneBridge", paired_client="10.77.42.2", progress=None)

    def test_phone_owned_transfer_requires_the_selected_phones_association(self):
        grant = {"id": str(uuid.uuid4()), "ssid": "DIRECT-xy-PB01234567", "psk": "p"*32, "port": 43891,
                 "pin": "i"*43, "token": "t"*43, "interface": "wlan0", "pairedClient": "192.168.49.1"}
        selected = bytes(range(32))
        other = bytes(reversed(selected))
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            with sqlite3.connect(state/"bridge.sqlite") as db:
                db.executescript("CREATE TABLE phone(pub TEXT); CREATE TABLE share_discovery(pub TEXT,secret TEXT); "
                                 "CREATE TABLE config(k TEXT,v TEXT); INSERT INTO config VALUES('selectedPhone','selected');")
                for phone, secret in (("selected", selected), ("other", other)):
                    db.execute("INSERT INTO phone VALUES(?)", (phone,))
                    db.execute("INSERT INTO share_discovery VALUES(?,?)",
                               (phone, base64.urlsafe_b64encode(secret).decode().rstrip("=")))
            for secret in (other, selected):
                ssid = owner_credentials(secret, phone=True)["ssid"]
                replies = {("xdg-user-dir","DOWNLOAD"): tmp, ("iw","dev","wlan0","info"): "  type managed",
                           ("iw","dev","wlan0","link"): "  SSID: "+ssid}
                with self.subTest(selected=secret==selected), patch("receive_share.STATE", state), \
                        patch("receive_share.cli", side_effect=lambda *args, **kwargs: replies[args]), \
                        patch("receive_share.pull") as transfer:
                    if secret == selected:
                        self.assertEqual(receive(grant), transfer.return_value)
                        transfer.assert_called_once_with(grant, "wlan0", state/"PhoneBridge", paired_client="192.168.49.1", progress=None)
                    else:
                        with self.assertRaisesRegex(ValueError, "Missing authenticated phone-owned group"):
                            receive(grant)
                        transfer.assert_not_called()

    def test_phone_owned_transfer_requires_the_direct_route_on_its_station(self):
        addresses = [{"addr_info": [{"local":"192.168.2.10", "prefixlen":24, "scope":"global"},
                                    {"local":"192.168.49.250", "prefixlen":32, "scope":"global"}]}]
        for route in ({"dev":"eth0"}, {"dev":"wlan0","gateway":"192.168.2.1"}):
            with self.subTest(route=route), patch("receive_share.cli", side_effect=[json.dumps(addresses), json.dumps([route])]):
                with self.assertRaisesRegex(ValueError, "not on the direct interface"):
                    pull({}, "wlan0", None, paired_client="192.168.49.1")

    def test_linux_band_hints_require_permitted_frequencies_and_sae(self):
        from receive_share import band_mask
        radio=" * 5180 MHz [36]\n * 5955 MHz [1]\n * 7105 MHz [231] (disabled)"
        self.assertEqual(band_mask(radio,True),3);self.assertEqual(band_mask(radio,False),1)
        self.assertEqual(band_mask(" * 5955 MHz [1] (disabled)",True),0)

    def test_connected_offer_rejects_an_address_outside_the_paired_group(self):
        addresses = [{"addr_info": [{"local": "10.77.42.1", "prefixlen": 29, "scope": "global"}]}]
        with patch("receive_share.cli", return_value=json.dumps(addresses)):
            for peer in ("10.77.42.1", "10.77.42.7", "192.168.49.1"):
                with self.subTest(peer=peer), self.assertRaisesRegex(ValueError, "outside the desktop call group"):
                    pull({}, "p2p-wlan0-1", None, paired_client=peer)

    def test_retry_uses_the_saved_prefix_and_duplicates_send_no_data(self):
        data=bytes(range(256))*1700
        with tempfile.TemporaryDirectory() as root:
            dest=Path(root)/"Downloads"/"PhoneBridge";cfg=Path(root)/"config"
            with patch.dict("os.environ",{"XDG_CONFIG_HOME":str(cfg)}):
                g={"token":"test","pin":"stable-phone","id":"fixture","version":2}
                file=metadata("resume.bin",data)
                def receive(body):
                    s=Duplex(frame(json.dumps([file]).encode())+body)
                    result=save_stream(s,dest,g)
                    raw=s.output.getvalue();start=8+len(g["token"])
                    n=int.from_bytes(raw[start:start+4],"big")
                    return result,json.loads(raw[start+4:start+4+n])
                with self.assertRaisesRegex(ValueError,"interrupted"):receive(data[:123456])
                self.assertFalse((dest.parent/"resume.bin").exists())
                result,plan=receive(data[123456:]);self.assertEqual(plan,[{"offset":123456,"skip":False}])
                self.assertEqual((dest.parent/"resume.bin").read_bytes(),data)
                result,plan=receive(b"");self.assertTrue(plan[0]["skip"]);self.assertEqual(result["skipped"],1)
                (dest.parent/"resume.bin").write_bytes(b"x"*len(data))
                result,plan=receive(data);self.assertEqual(plan,[{"offset":0,"skip":False}])
                self.assertEqual((dest.parent/"resume (1).bin").read_bytes(),data)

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

    def test_receiving_progress_counts_payload_and_preserves_receipt(self):
        chunks=[b"a"*400000,b"b"*350000]
        body=b"".join(chunks)
        rows=[metadata("file"+str(i),data) for i,data in enumerate(chunks)]
        stream=Duplex(frame(json.dumps(rows).encode())+body)
        samples=[]
        with tempfile.TemporaryDirectory() as tmp, patch("receive_share.time.monotonic",side_effect=range(16)):
            result=save_stream(stream,Path(tmp),{"token":"test-only","id":"fixture"},lambda *values:samples.append(values))
        self.assertEqual(result,{"bytes":len(body),"saved":2})
        self.assertEqual(samples[0],(0,len(body),2))
        self.assertEqual(samples[-1],(len(body),len(body),2))
        self.assertEqual([x[0] for x in samples],sorted(x[0] for x in samples))
        self.assertTrue(any(0<x[0]<len(body) for x in samples))
        self.assertTrue(stream.output.getvalue().endswith(frame(b"saved/fixture")))

    def test_corruption_and_truncation_do_not_publish_any_files(self):
        for invalid in [b"hi",b"xx",b"",b"x"]:
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as tmp:
                dest=Path(tmp)
                with self.assertRaises(ValueError):
                    self.send(dest,[metadata("first",b"1"),metadata("second",b"ok")],b"1"+invalid)
                self.assertEqual(list(dest.iterdir()),[])

    def test_one_tebibyte_manifest_boundaries_without_allocating_payload(self):
        tib=1 << 40
        base=metadata("size.bin",b"")
        with tempfile.TemporaryDirectory() as tmp:
            dest=Path(tmp)/"dest"
            for sizes in ([tib],[tib-1,1],[tib,1],[tib+1]):
                rows=[dict(base,size=n) for n in sizes]
                stream=Duplex(frame(json.dumps(rows).encode()))
                with self.subTest(sizes=sizes),patch("receive_share.save_resumable",return_value="accepted") as save:
                    if sum(sizes)<=tib:
                        self.assertEqual("accepted",save_stream(stream,dest,{"token":"test","version":2}));self.assertEqual(tib,save.call_args.args[4])
                    else:
                        with self.assertRaises(ValueError):save_stream(stream,dest,{"token":"test","version":2})
                        save.assert_not_called()

    def test_invalid_claims_create_no_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest=Path(tmp)
            for size in [-1,(1 << 40)+1,True]:
                with self.assertRaises(ValueError):self.send(dest,[dict(metadata("test",b""),size=size)],b"")
            self.assertEqual(list(dest.iterdir()),[])

if __name__=="__main__":unittest.main()
