"""The desktop and Android share this synthetic MAC vector. No radio or pairing keys are needed."""
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from share_bluetooth import desktop_ready, packet, ready_peer

key=bytes(range(32));keys={"saved":key};slot=123456;beacon=desktop_ready(key,slot)
assert beacon.hex()=="0200d3100cf0e3b442a7"
for now in (slot-1,slot,slot+1):assert ready_peer(beacon,keys,now)=="saved"
for now in (slot-2,slot+2):assert ready_peer(beacon,keys,now) is None
assert ready_peer(beacon,{"other":key[::-1]},slot) is None
assert ready_peer(packet(key,"paired-phone",0,slot),keys,slot) is None
assert ready_peer(beacon[:8],keys,slot) is None
