"""The desktop and Android share this synthetic MAC vector. No radio or pairing keys are needed."""
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from share_bluetooth import desktop_ready, desktop_join, desktop_return, owner_ack, packet, ready_peer

key=bytes(range(32));keys={"saved":key};slot=123456;beacon=desktop_ready(key,slot)
assert beacon.hex()=="0200d3100cf0e3b442a7"
for now in (slot-1,slot,slot+1):assert ready_peer(beacon,keys,now)=="saved"
for now in (slot-2,slot+2):assert ready_peer(beacon,keys,now) is None
assert ready_peer(beacon,{"other":key[::-1]},slot) is None
assert ready_peer(packet(key,"paired-phone",0,slot),keys,slot) is None
assert ready_peer(beacon[:8],keys,slot) is None

join=desktop_join(key,slot)
assert join.hex()=="0300ce72f3ef8fe8058a"
assert ready_peer(join,keys,slot)=="saved" and ready_peer(join,keys,slot+2) is None
assert ready_peer(b"\x02"+join[1:],keys,slot) is None

announcement=bytes.fromhex("899e1d8f66bc82f37ae1")
assert owner_ack(key,announcement).hex()=="05002ca80c74cd654446"
assert owner_ack(key[::-1],announcement)!=owner_ack(key,announcement)

returning=desktop_return(key,slot)
assert ready_peer(returning, keys, slot)=="saved"
assert ready_peer(returning, {"other":key[::-1]}, slot) is None
assert ready_peer(returning, keys, slot+2) is None
assert owner_ack(key,returning)!=owner_ack(key,join)
