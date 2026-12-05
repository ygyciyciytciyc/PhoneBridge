"""Real encrypted restic repositories with synthetic Android files and record collections."""
import base64
import hashlib
import json
import os
from pathlib import Path
import random
import shutil
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "desktop"))
from backup_store import Phone, Repository, runtime


class Fixture(Phone):
    def __init__(self, label):
        super().__init__(base64.urlsafe_b64encode(hashlib.sha256(label.encode()).digest()).rstrip(b"=").decode())
        self.root = runtime() / "mounts" / self.files
        self.root.mkdir(parents=True)
        self.card = b'{"kind":"contact-card","format":1,"data":{"name":"Generated A"}}'
        self.source = "generated-tree"

    def folder(self, start=False, writing=False):
        return {"path": str(self.root), "source": self.source, "grant":"test-grant"}

    def fetch(self, kind, dest):
        assert kind == "contact-card"
        dest.write_bytes(self.card)

    def restore_record(self, kind, src):
        assert kind == "contact-card"
        self.card = src.read_bytes()


def refused(fn):
    try:
        fn()
    except (OSError, ValueError):
        return
    raise AssertionError("Operation should have been refused")


def verify(temp):
    os.environ["XDG_RUNTIME_DIR"] = str(temp)
    os.environ["XDG_CACHE_HOME"] = str(temp / "cache")
    a, b = Fixture("a"), Fixture("b")
    repo = Repository(temp / "encrypted", "passphrase used by this test only")
    doc = a.root / "Documents"
    doc.mkdir()
    (doc / "empty").mkdir()
    data = random.Random(1973).randbytes(17*1024*1024)
    big = doc / "[work]*.bin"
    big.write_bytes(data)
    original = a.card
    (a.root / "do-not-copy").write_text("unselected file")
    (doc / "compress.txt").write_bytes(b"compressible test text " * 250000)
    first = repo.backup(a, ["Documents"], ["contact-card"])
    ident = first["snapshot_id"]
    assert first["data_added_packed"] < first["total_bytes_processed"] - 4_000_000
    with big.open("r+b") as stream:
        stream.seek(15*1024*1024)
        stream.write(b"changed!")
    a.card = b'{"kind":"contact-card","format":1,"data":{"name":"Generated B"}}'
    second = repo.backup(a, ["Documents"], ["contact-card"])
    assert second["data_added"] < len(data)//2
    repo.backup(b, [], ["contact-card"])
    assert len(repo.snapshots(a.device)) == 2 and len(repo.snapshots(b.device)) == 1
    files = repo.entries(a, ident)
    expected = a.files + "/Documents/[work]*.bin"
    assert expected in files and all("do-not-copy" not in p for p in files)
    # An offline or replaced tree cannot publish a partial snapshot.
    active_folder = a.folder
    def revoked(start=False, writing=False):
        if start:
            return active_folder(start=True)
        raise ValueError("Test folder was revoked")
    a.folder = revoked
    refused(lambda: repo.backup(a, ["Documents"], []))
    a.folder = active_folder
    assert len(repo.snapshots(a.device)) == 2
    assert not any(t.startswith("phonebridge-pending-") for row in json.loads(repo.run("snapshots","--json")) for t in row["tags"])
    repo.run("check", "--read-data")
    old_source = a.source
    a.source = "another-folder"
    refused(lambda: repo.restore(a, ident, [expected]))
    a.source = old_source
    refused(lambda: repo.restore(b, ident, [expected]))
    refused(lambda: Repository(repo.path,"different").snapshots())
    refused(lambda: repo.restore(a, ident, ["../outside"]))
    untouched = doc / "compress.txt"
    untouched.write_text("keep working text")
    assert repo.restore(a, ident, [expected, a.records]) == 2
    assert big.read_bytes() == data and a.card == original and untouched.read_text() == "keep working text"
    export = temp / "export"
    export.mkdir()
    assert repo.restore(a, ident, [a.files + "/Documents"], export) == 2
    assert (export / "Folders/Documents/empty").is_dir()
    shutil.rmtree(export / "Folders")
    (export / "Folders").symlink_to(doc)
    refused(lambda: repo.restore(a, ident, [expected], export))
    refused(lambda: repo.retain(a, (0,0,0,0)))
    repo.retain(a, (1,0,0,0))
    assert [s["id"] for s in repo.snapshots(a.device)] == [second["snapshot_id"]] and len(repo.snapshots(b.device)) == 1
    print("Verified encrypted repository v2, compressed and deduplicated blocks, snapshots, exact file and record restore, and per-phone retention.")
    print("First and second snapshots added", first["data_added_packed"], second["data_added_packed"], "packed bytes")


if __name__ == "__main__":
    if not shutil.which("restic") and not (Path.home() / ".local/bin/restic").is_file():
        sys.exit(77)
    with tempfile.TemporaryDirectory() as work:
        verify(Path(work))
