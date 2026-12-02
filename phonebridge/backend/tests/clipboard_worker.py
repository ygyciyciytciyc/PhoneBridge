"""Exercise the same worker wl-paste runs, without accessing the system clipboard."""
from pathlib import Path
import io, sys
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from clipboard_wayland import event

assert event(io.BytesIO("Example Ω\n".encode()),"data")=={"text":"Example Ω\n"}
for state in ("sensitive","nil","clear"):
    assert event(io.BytesIO(b"private"),state) is None
for data in (b"",b"\xff",b"x"*24577):
    assert event(io.BytesIO(data),"data") is None
assert len(event(io.BytesIO(b"x"*24576),"data")["text"])==24576
print("PASS Wayland text, byte limits, sensitive and empty clip handling")
