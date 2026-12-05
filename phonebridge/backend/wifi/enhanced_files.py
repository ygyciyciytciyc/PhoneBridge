"""Paired, file-only desktop endpoint. Both network and accessory clients use pinned TLS."""
import base64
import contextlib
import hashlib
import hmac
import json
import mimetypes
import os
from pathlib import Path
import re
import shutil
import sqlite3
import ssl
import sys
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from receive_share import DEFAULT_FILES, LIMIT, MANIFEST_BYTES, MAX_FILES, receiving_folder, safe_name

PORT = 43892
BLOCK = 256 * 1024
DESKTOP = "desktop"


def encode(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def access_key(secret):
    return encode(hmac.digest(base64.urlsafe_b64decode(secret + "="),
                              b"PhoneBridge files v1\nenhanced desktop access", "sha256"))


def identities(home):
    # Re-check pairing for each request so that forgetting a phone also revokes file access.
    with contextlib.closing(sqlite3.connect((home / "bridge.sqlite").as_uri() + "?mode=ro", uri=True)) as db:
        return {encode(hashlib.sha256(pub.encode()).digest()): (label, access_key(secret))
                for pub, label, secret in db.execute("SELECT pub,label,secret FROM phone JOIN share_discovery USING(pub)")}


def checked_files(files, limit):
    if not isinstance(files, list) or not 1 <= len(files) <= limit:
        raise ValueError(f"This device allows {limit} files per transfer")
    for f in files:
        safe_name(f["name"])
        if (type(f["size"]) is not int or not 0 <= f["size"] <= LIMIT
                or not re.fullmatch("[a-f0-9]{64}", f["hash"]) or len(f["mime"]) > 128):
            raise ValueError("Invalid file metadata")
    if sum(f["size"] for f in files) > LIMIT:
        raise ValueError("Selection exceeds 1 TiB")


def sync_path(root, peer, tree, path):
    if not re.fullmatch("[0-9a-f]{64}", tree) or not path or len(path) > 2048:
        raise ValueError("Invalid sync folder")
    parts = path.split("/")
    if any(p in ("", ".", "..") or len(p.encode()) > 255 or "\\" in p or "\x00" in p for p in parts):
        raise ValueError("Invalid relative sync path")
    dest = root / "PhoneBridge Sync" / peer / tree
    path = dest.joinpath(*parts)
    if path.resolve() != path or not path.is_relative_to(dest):
        raise ValueError("Unsupported sync path")
    return path


class Hub:
    def __init__(self, work, downloads, peers, emit):
        self.work, self.downloads, self.peers, self.emit = work, downloads, peers, emit
        self.lock = threading.RLock()
        self.online = {}
        self.conditions = {}
        self.job = None
        self.preparing = None
        self.preparing_id = ""
        self.results = {}
        self.sync_hashes = {}
        self.limit = DEFAULT_FILES
        self.last = {"phase": "Idle"}
        self.last_report = 0

    def snapshot(self):
        with self.lock:
            now = time.monotonic()
            phones = [{"id": k, "name": label} for k, (stamp, label, _) in self.online.items() if now - stamp < 45]
            state = dict(self.last, phones=phones, queueConditions={p["id"]: self.conditions[p["id"]] for p in phones if p["id"] in self.conditions})
            if self.preparing:
                state.update(phase="Preparing", queueId=self.preparing_id, message="Checking selected files", canCancel=True)
            if self.job:
                j = self.job
                sending = j["owner"] == DESKTOP or j["phase"] == "offered"
                done = sum(j["counts"])
                state.update(phase="Sending" if sending else "Receiving", queueId=j["queueId"], message=j["message"],
                             fileCount=len(j["files"]), totalBytes=j["total"], transferredBytes=done,
                             bitsPerSecond=int(done * 8 / max(.1, now - j["started"])), canCancel=True)
            return state

    def report(self, force=False):
        with self.lock:
            now = time.monotonic()
            if force or now - self.last_report >= .5:
                self.last_report = now
                self.emit(self.snapshot())

    def poll(self, peer, limit, conditions=None):
        with self.lock:
            name = self.peers()[peer][0]
            self.online[peer] = (time.monotonic(), name, limit)
            if isinstance(conditions, dict) and isinstance(conditions.get("hold"), str) and len(conditions["hold"]) <= 160 and all(
                type(conditions.get(k)) is int and 0 <= conditions[k] <= (1 << 62) for k in ("free", "chargeFrom")
            ) and all(type(conditions.get(k)) is bool for k in ("unmetered", "overnight")):
                self.conditions[peer] = {k: conditions[k] for k in ("hold", "free", "chargeFrom", "unmetered", "overnight")}
            else:
                self.conditions.pop(peer, None)
            j = self.job
            offer = None
            if j and j["target"] == peer and j["phase"] == "offered":
                offer = {"id": j["id"], "name": j["name"], "files": j["files"]}
            self.report()
            return dict(phones=[p for p in self.snapshot()["phones"] if p["id"] != peer],
                        offer=offer, maxFiles=self.limit)

    def start(self, owner, target, files, paths=None, sync=None, queue_id=""):
        with self.lock:
            if self.job or self.preparing:
                raise ValueError("Another transfer is in progress")
            peers = self.peers()
            if owner == target or (target != DESKTOP and (target not in peers or
                    target not in self.online or time.monotonic() - self.online[target][0] >= 45)):
                raise ValueError("Choose an available receiving phone")
            checked_files(files, min(self.limit, self.online[target][2]) if target != DESKTOP else self.limit)
            if sync and (target != DESKTOP or len(files) != 1 or len(sync["paths"]) != 1):
                raise ValueError("Invalid sync batch")
            destinations = [sync_path(self.downloads, owner, sync["tree"], p) for p in sync["paths"]] if sync else []
            if len(set(destinations)) != len(destinations):
                raise ValueError("Duplicate sync destination")
            batch = str(uuid.uuid4())
            folder = self.work / batch
            folder.mkdir(mode=0o700)
            now = time.monotonic()
            self.job = dict(id=batch, queueId=queue_id, owner=owner, target=target, name="Desktop" if owner == DESKTOP else peers[owner][0],
                            files=files, paths=paths, folder=folder, sync=destinations, busy=set(), completed=set(), staged={}, served=set(),
                            phase="offered" if paths else "upload", started=now, touched=now, counts=[0]*len(files),
                            total=sum(f["size"] for f in files), message="Waiting for the receiving phone" if paths else "Receiving files")
            self.report(True)
            return {"id": batch}

    def current(self, batch, peer, role):
        j = self.job
        if not j or j["id"] != batch or j[role] != peer:
            raise ValueError("Transfer unavailable")
        return j

    def count(self, j, index, n):
        with self.lock:
            if self.job is not j:
                raise ValueError("Transfer stopped")
            j["counts"][index] = n
            j["touched"] = time.monotonic()
            self.report()

    @contextlib.contextmanager
    def lane(self, batch, peer, index, upload):
        with self.lock:
            j = self.current(batch, peer, "owner" if upload else "target")
            if (j["phase"] != ("upload" if upload else "offered") or not 0 <= index < len(j["files"])
                    or index in j["busy"] or len(j["busy"]) >= 8):
                raise ValueError("File stream unavailable")
            j["busy"].add(index)
            j["touched"] = time.monotonic()
        try:
            yield j, j["files"][index]
        finally:
            with self.lock:
                j["busy"].discard(index)

    def put(self, batch, peer, index, length, stream):
        with self.lane(batch, peer, index, True) as (j, f):
            if length != f["size"]:
                raise ValueError("Source size changed")
            if j["target"] == DESKTOP:
                name = safe_name(f["name"])
                dest = (j["sync"][index] if j["sync"] else
                        receiving_folder(self.downloads / "PhoneBridge", name) / name)
            else:
                dest = j["folder"] / str(index)
            dest.parent.mkdir(parents=True, exist_ok=True)
            out = tempfile.NamedTemporaryFile(dir=dest.parent, prefix=".phonebridge-", suffix=".part", delete=False)
            tmp = Path(out.name)
            try:
                sha = hashlib.sha256()
                count = 0
                with out:
                    while count < length:
                        data = stream.read(min(BLOCK, length-count))
                        if not data:
                            raise ValueError("Source ended early")
                        out.write(data)
                        sha.update(data)
                        count += len(data)
                        self.count(j, index, count)
                    out.flush()
                    os.fsync(out.fileno())
                if sha.hexdigest() != f["hash"]:
                    raise ValueError("Source checksum changed")
                with self.lock:
                    self.current(batch, peer, "owner")
                    old = j["staged"].get(index)
                    if old:
                        old[0].unlink(missing_ok=True)
                    j["staged"][index] = (tmp, dest)
                    j["completed"].add(index)
            except BaseException:
                tmp.unlink(missing_ok=True)
                raise

    def get(self, batch, peer, index, send_headers, out):
        with self.lane(batch, peer, index, False) as (j, f):
            path = j["paths"][index] if j["paths"] else j["staged"][index][0]
            with path.open("rb") as src:
                if os.fstat(src.fileno()).st_size != f["size"]:
                    raise ValueError("Source size changed")
                send_headers(f["size"])
                count = 0
                while count < f["size"]:
                    data = src.read(min(BLOCK, f["size"]-count))
                    if not data:
                        raise ValueError("Source ended early")
                    out.write(data)
                    count += len(data)
                    self.count(j, index, count)
                with self.lock:
                    j["served"].add(index)

    def finish(self, j, ok, message):
        self.results[j["id"]] = (time.monotonic(), j["owner"], j["target"], ok, message)
        self.job = None
        self.last = dict(queueId=j["queueId"], phase=("Received" if j["target"] == DESKTOP else "Sent") if ok else ("Cancelled" if message=="Transfer cancelled" else "Failed"),
                         message=message, totalBytes=j["total"], transferredBytes=sum(j["counts"]),
                         fileCount=len(j["files"]), canCancel=False)
        for tmp, _ in j["staged"].values():
            tmp.unlink(missing_ok=True)
        shutil.rmtree(j["folder"], ignore_errors=True)
        self.report(True)

    def commit(self, batch, peer):
        with self.lock:
            result = self.results.get(batch)
            if result and result[1] == peer and result[3]:
                return
            j = self.current(batch, peer, "owner")
            if j["phase"] == "offered":
                return
            if j["busy"] or len(j["completed"]) != len(j["files"]):
                raise ValueError("Files are still in progress")
            if j["target"] != DESKTOP:
                j.update(phase="offered", message="Waiting for the receiving phone",
                         counts=[0]*len(j["files"]), started=time.monotonic(), touched=time.monotonic())
                self.report(True)
                return
            created = []
            try:
                for index in range(len(j["files"])):
                    tmp, dest = j["staged"][index]
                    if j["sync"]:
                        # Sync jobs update one selected file atomically on its own filesystem.
                        tmp.replace(dest)
                        continue
                    for suffix in range(10000):
                        target = dest if not suffix else dest.with_name(f"{dest.stem} ({suffix}){dest.suffix}")
                        try:
                            os.link(tmp, target)
                            created.append(target)
                            break
                        except FileExistsError:
                            continue
                    else:
                        raise ValueError("Cannot allocate a destination filename")
            except BaseException:
                for path in created:
                    path.unlink(missing_ok=True)
                raise
            self.finish(j, True, "Saved to the desktop")

    def status(self, batch, peer):
        with self.lock:
            if self.job and batch == self.job["id"] and peer in (self.job["owner"], self.job["target"]):
                return {"state": "pending"}
            result = self.results.get(batch)
            if not result or peer not in result[1:3]:
                raise ValueError("Transfer unavailable")
            return {"state": "saved" if result[3] else "stopped", "message": result[4]}

    def stop(self, batch, peer, receipt=False):
        with self.lock:
            result = self.results.get(batch)
            if receipt and result and result[2] == peer and result[3]:
                return
            j = self.job
            if not j or batch != j["id"] or (peer != DESKTOP and peer not in (j["owner"], j["target"])):
                raise ValueError("Transfer unavailable")
            if receipt and (peer != j["target"] or j["phase"] != "offered" or len(j["served"]) != len(j["files"])):
                raise ValueError("Receipt unavailable")
            self.finish(j, receipt, "Phone confirmed delivery" if receipt else "Transfer cancelled")

    def cancel(self):
        with self.lock:
            if self.preparing:
                self.preparing.set()
                self.preparing = None
                self.last = {"phase":"Cancelled", "queueId":self.preparing_id, "message":"Transfer cancelled"}
                self.report(True)
            if self.job:
                self.stop(self.job["id"], DESKTOP)

    def sync_matches(self, peer, data):
        dest = sync_path(self.downloads,peer,data["tree"],data["path"])
        try:
            st = dest.stat()
        except FileNotFoundError:
            return False
        if not dest.is_file() or st.st_size != data["size"]:
            return False
        stamp = (st.st_dev,st.st_ino,st.st_size,st.st_mtime_ns,st.st_ctime_ns)
        with self.lock:
            cached = self.sync_hashes.get(dest)
        if not cached or cached[0] != stamp:
            cached = (stamp,file_hash(dest))
            with self.lock:
                if len(self.sync_hashes)>=16384:
                    self.sync_hashes.clear()
                self.sync_hashes[dest] = cached
        return cached[1] == data["hash"]

    def queue_local(self, target, paths, queue_id=""):
        with self.lock:
            if self.job or self.preparing:
                raise ValueError("Another transfer is in progress")
            if not 1 <= len(paths) <= self.limit or any(not p.is_absolute() or not p.is_file() for p in paths):
                raise ValueError("Select readable files within the file limit")
            if sum(p.stat().st_size for p in paths) > LIMIT:
                raise ValueError("Selection exceeds 1 TiB")
            stop = self.preparing = threading.Event()
            self.preparing_id = queue_id
            self.report(True)
        def prepare():
            try:
                files = []
                for p in paths:
                    sha = hashlib.sha256()
                    with p.open("rb") as src:
                        size = os.fstat(src.fileno()).st_size
                        while data := src.read(BLOCK):
                            if stop.is_set():
                                return
                            sha.update(data)
                    files.append(dict(name=p.name,size=size,hash=sha.hexdigest(),
                                      mime=mimetypes.guess_type(p.name)[0] or "application/octet-stream"))
                with self.lock:
                    if not stop.is_set():
                        self.preparing = None
                        self.start(DESKTOP, target, files, paths, queue_id=queue_id)
            except (OSError, ValueError) as e:
                with self.lock:
                    if not stop.is_set():
                        self.preparing = None
                        self.last = {"phase":"Failed","queueId":queue_id,"message":str(e)[:160]}
                        self.report(True)
        threading.Thread(target=prepare,daemon=True).start()

    def maintain(self):
        with self.lock:
            now = time.monotonic()
            self.results = {k:v for k,v in self.results.items() if now-v[0]<1800}
            self.online = {k:v for k,v in self.online.items() if now-v[0]<45}
            if self.job and now-self.job["touched"]>600:
                self.finish(self.job, False, "Transfer expired")
            self.report(True)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, code, size, kind):
        self.send_response(code)
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Type", kind)
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()
        self.sent_headers = True

    def handle_request(self):
        self.sent_headers = False
        hub = self.server.hub
        try:
            auth = self.headers.get("Authorization", "")
            peer = next((p for p, (_, key) in hub.peers().items()
                         if hmac.compare_digest(auth.encode(), ("Bearer " + key).encode())), None)
            if not peer:
                self.respond(403, 0, "text/plain")
                return
            parts = self.path.strip("/").split("/")
            length = int(self.headers.get("Content-Length", "0"))
            result = {}
            if self.command == "POST":
                if not 0 <= length <= MANIFEST_BYTES:
                    raise ValueError("Invalid request size")
                data = json.loads(self.rfile.read(length) or b"{}")
                op = self.path
                if op == "/poll":
                    limit = data["maxFiles"]
                    if type(limit) != int or not 1 <= limit <= MAX_FILES:
                        raise ValueError("Invalid file limit")
                    result = hub.poll(peer, limit, data.get("queueConditions"))
                elif op == "/offer":
                    result = hub.start(peer, data["target"], data["files"], sync=data.get("sync"))
                elif op == "/commit":
                    hub.commit(data["id"], peer)
                elif op in ("/receipt", "/cancel"):
                    hub.stop(data["id"], peer, op == "/receipt")
                elif op == "/status":
                    result = hub.status(data["id"], peer)
                elif op == "/sync/check":
                    result = {"matches": hub.sync_matches(peer, data)}
                else:
                    raise ValueError("Unknown operation")
            elif len(parts) == 3 and parts[0] == "file":
                if self.command == "PUT":
                    hub.put(parts[1], peer, int(parts[2]), length, self.rfile)
                else:
                    hub.get(parts[1], peer, int(parts[2]), lambda n:self.respond(200,n,"application/octet-stream"), self.wfile)
                    return
            else:
                raise ValueError("Unknown stream")
            body = json.dumps(result, separators=(",",":")).encode()
            self.respond(200,len(body),"application/json")
            self.wfile.write(body)
        except (ValueError, KeyError, TypeError, OSError, sqlite3.Error) as e:
            if not self.sent_headers:
                body = str(e).encode()[:180] if isinstance(e, ValueError) else b"File or pairing unavailable"
                self.respond(409,len(body),"text/plain")
                self.wfile.write(body)

    do_GET = do_PUT = do_POST = handle_request


def file_hash(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


class Server(ThreadingHTTPServer):
    daemon_threads = True
    def __init__(self, addr, hub, tls):
        self.hub, self.tls = hub, tls
        self.slots = threading.BoundedSemaphore(24)
        super().__init__(addr, Handler)

    def process_request(self, sock, addr):
        if not self.slots.acquire(False):
            sock.close()
            return
        super().process_request(sock, addr)

    def process_request_thread(self, sock, addr):
        try:
            sock.settimeout(8)
            with self.tls.wrap_socket(sock, server_side=True) as secure:
                secure.settimeout(90)
                self.finish_request(secure, addr)
        except (OSError, ssl.SSLError):
            pass
        finally:
            sock.close()
            self.slots.release()


def run(home, downloads, port=PORT):
    os.umask(0o077)
    stdout = threading.Lock()
    def event(data):
        with stdout:
            print(json.dumps(data, separators=(",",":")), flush=True)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(home/"identity.pem", home/"identity.key")
    with tempfile.TemporaryDirectory(prefix="enhanced-", dir=home) as work:
        hub = Hub(Path(work), downloads, lambda:identities(home), event)
        with Server((("127.0.0.1" if "--isolated" in sys.argv else ""), (0 if "--isolated" in sys.argv else port)), hub, tls) as server:
            threading.Thread(target=server.serve_forever, daemon=True).start()
            def maintenance():
                while True:
                    time.sleep(10)
                    hub.maintain()
            threading.Thread(target=maintenance, daemon=True).start()
            hub.report(True)
            for line in sys.stdin:
                req = {}
                try:
                    req = json.loads(line)
                    if req["op"] == "limit":
                        limit = int(req["maxFiles"])
                        if 1 <= limit <= MAX_FILES:
                            hub.limit = limit
                    elif req["op"] == "cancel":
                        hub.cancel()
                    elif req["op"] == "send":
                        hub.queue_local(req["target"], [Path(p) for p in req["paths"]], req.get("queueId",""))
                except (KeyError, TypeError, OSError, ValueError) as e:
                    with hub.lock:
                        if not hub.job:
                            hub.last = {"phase":"Failed", "queueId":req.get("queueId","") if isinstance(req,dict) else "", "message":str(e)[:160]}
                        hub.report(True)
            server.shutdown()
            hub.cancel()


if __name__ == "__main__":
    run(Path(sys.argv[1]), Path(sys.argv[2]))
