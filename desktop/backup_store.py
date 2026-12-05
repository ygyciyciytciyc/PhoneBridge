"""Versioned backups of an explicitly paired phone. Restic owns the on-disk format."""
import base64
from contextlib import contextmanager, suppress
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import socket
import subprocess
import tempfile
import uuid

TAG = "phonebridge-v1"
RECORDS = ("contact-card", "transfer-policy", "journal", "screening-rules", "speed-dial", "sms-drafts", "pinned-clipboard")
LIMIT = 32 * 1024 * 1024


def runtime():
    return Path(os.environ["XDG_RUNTIME_DIR"]) / "phonebridge"


def ipc(op, **payload):
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(25)
        sock.connect(str(runtime() / "control.sock"))
        sock.sendall(json.dumps({"op": op, "payload": payload}).encode() + b"\n")
        with sock.makefile("rb") as stream:
            response = json.loads(stream.readline(1024 * 1024))
    if response.get("ok") is False:
        raise ValueError(response.get("error") or response.get("message") or "The phone declined this operation")
    return response


def relative(name):
    parts = name.split("/")
    if not name or any(part in ("", ".", "..") or "\0" in part for part in parts):
        raise ValueError("Invalid backup path")
    return PurePosixPath(*parts)


def checksum(path):
    with path.open("rb") as stream:
        value = hashlib.file_digest(stream, "sha256").digest()
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode()


class Phone:
    def __init__(self, device):
        if not re.fullmatch(r"[A-Za-z0-9_-]{43}", device):
            raise ValueError("Select a paired phone")
        self.device = device
        suffix = base64.urlsafe_b64decode(device + "=")[:6].hex()
        self.files = "Android-" + suffix
        self.records = "Records-" + suffix

    def folder(self, start=False, writing=False):
        state = ipc("files.mount.status")
        if state.get("deviceId") != self.device or not state.get("available") or not state.get("source"):
            raise ValueError("Select this phone in Devices and choose its folder in Share → Desktop folder")
        if start and not state["online"]:
            ipc("files.mount.start")
            state = self.folder(writing=writing)
        if not state["online"] or state["deviceId"] != self.device or Path(state["path"]).name != self.files:
            raise ValueError("The selected phone folder is offline")
        if writing and not state["edit"]:
            raise ValueError("Allow editing the selected folder on the phone to restore files")
        return state

    def record(self, action, **params):
        return ipc("backup.records", deviceId=self.device, action=action, **params)

    def fetch(self, kind, dest):
        info = self.record("open", kind=kind)
        try:
            if not 0 < info["size"] <= LIMIT:
                raise ValueError("Invalid record collection size")
            with dest.open("xb") as out:
                while out.tell() < info["size"]:
                    block = base64.b64decode(self.record("read", token=info["token"], offset=out.tell())["data"], validate=True)
                    if not 0 < len(block) <= min(32768, info["size"] - out.tell()):
                        raise ValueError("Incomplete record collection")
                    out.write(block)
            if checksum(dest) != info["hash"]:
                raise ValueError("Record collection checksum mismatch")
        finally:
            with suppress(OSError, ValueError):
                self.record("close", token=info["token"])

    def restore_record(self, kind, src):
        size = src.stat().st_size
        if not 0 < size <= LIMIT:
            raise ValueError("Invalid record collection size")
        token = self.record("begin", kind=kind, size=size, hash=checksum(src))["token"]
        try:
            with src.open("rb") as stream:
                while chunk := stream.read(32768):
                    self.record("write", token=token, offset=stream.tell()-len(chunk), data=base64.b64encode(chunk).decode())
            self.record("commit", token=token)
        finally:
            with suppress(OSError, ValueError):
                self.record("close", token=token)


@contextmanager
def locked(name):
    work = runtime() / "backups"
    work.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (work / (hashlib.sha256(os.fsencode(name)).hexdigest() + ".lock")).open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("Another backup operation is using this phone or repository") from None
        yield


@contextmanager
def child_dir(root_fd, components):
    # Retain directory handles across writes, even if an ancestor is renamed or the phone disconnects.
    current = os.dup(root_fd)
    try:
        for part in components:
            try:
                os.mkdir(part, 0o700, dir_fd=current)
            except FileExistsError:
                pass
            child = os.open(part, os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY, dir_fd=current)
            os.close(current)
            current = child
        yield current
    finally:
        os.close(current)


class Repository:
    def __init__(self, path, password):
        if not password or not str(path).strip():
            raise ValueError("Choose a repository and enter its passphrase")
        self.path = Path(path).expanduser().resolve()
        self.password = password
        self.binary = shutil.which("restic") or str(Path.home() / ".local/bin/restic")
        if not os.access(self.binary, os.X_OK):
            raise ValueError("Install the restic package to use versioned backups")

    def run(self, *args, cwd=None, out=None):
        env = {k: v for k, v in os.environ.items() if not k.startswith("RESTIC_")}
        env["RESTIC_PASSWORD"] = self.password
        result = subprocess.run([self.binary, "-r", str(self.path), "--compression", "max", *args],
                                cwd=cwd, env=env, stdout=out if out is not None else subprocess.PIPE,
                                stdin=subprocess.DEVNULL, stderr=subprocess.PIPE)
        if result.returncode:
            raise ValueError(result.stderr.decode(errors="replace").strip()[-1200:] or "Backup command failed")
        return result.stdout

    def initialize(self):
        if not (self.path / "config").exists():
            if self.path.exists() and any(self.path.iterdir()):
                raise ValueError("Use an empty directory for a new backup repository")
            self.path.mkdir(parents=True, mode=0o700, exist_ok=True)
            self.run("init", "--repository-version", "2")
        if json.loads(self.run("cat", "config"))["version"] != 2:
            raise ValueError("Choose a version 2 restic repository for Zstandard compression")

    def snapshots(self, device=None):
        args = ["snapshots", "--json", "--tag", TAG]
        if device:
            args += ["--host", device]
        return sorted(json.loads(self.run(*args)) or [], key=lambda s: (s["time"], s["id"]), reverse=True)

    def snapshot(self, phone, snap):
        if not re.fullmatch("[0-9a-f]{64}", snap):
            raise ValueError("Choose a complete snapshot")
        for row in self.snapshots(phone.device):
            if row["id"] == snap:
                return row
        raise ValueError("Snapshot is unavailable for the selected phone")

    def discard_pending(self, device, tag=None):
        args = ["snapshots", "--host", device, "--json"]
        if tag:
            args += ["--tag", tag]
        remove = []
        for row in json.loads(self.run(*args)) or []:
            tags = row.get("tags", [])
            if TAG in tags or not any(re.fullmatch(r"phonebridge-pending-[0-9a-f]{32}", t) for t in tags):
                continue
            age = datetime.now(timezone.utc) - datetime.fromisoformat(row["time"])
            if tag in tags or age.days >= 1:
                remove.append(row["id"])
        if remove:
            self.run("forget", *remove)

    def backup(self, phone, paths, kinds):
        """Paths are relative to the active Android tree. An empty string selects the whole tree."""
        if not paths and not kinds:
            raise ValueError("Select a folder or a record collection")
        if set(kinds) - set(RECORDS):
            raise ValueError("Unknown record collection")
        with locked(str(self.path)), locked(phone.device):
            self.initialize()
            self.discard_pending(phone.device)
            old = self.snapshots(phone.device)
            mount = phone.folder(start=True) if paths else None
            parent = Path(mount["path"]).parent if mount else runtime() / "mounts"
            parent.mkdir(exist_ok=True, mode=0o700)
            if mount and (self.path.is_relative_to(mount["path"]) or Path(mount["path"]).is_relative_to(self.path)):
                raise ValueError("The backup repository must be separate from the phone folder")
            source_tag = "tree-" + mount["source"] if mount else "records-only"
            staging = parent / phone.records
            sources = [str(Path(phone.files) / relative(p)) if p else phone.files for p in paths]
            for name in sources:
                source = parent / name
                if not source.exists() or source.resolve() != source:
                    raise ValueError("A selected folder is missing or links outside the phone folder")
            # This application-owned directory is protected by the per-phone lock and lives in XDG_RUNTIME_DIR.
            if staging.exists():
                shutil.rmtree(staging)
            stage_tag = "phonebridge-pending-" + uuid.uuid4().hex
            unpublished = False
            try:
                if kinds:
                    staging.mkdir(mode=0o700)
                    for kind in dict.fromkeys(kinds):
                        phone.fetch(kind, staging / (kind + ".json"))
                    sources.append(staging.name)
                args = ["backup", "--json", "--host", phone.device, "--tag", stage_tag, "--tag", source_tag]
                previous = next((s for s in old if source_tag in s["tags"]), None)
                if previous:
                    args += ["--parent", previous["id"]]
                # Some DocumentsProviders round write timestamps to whole seconds. Re-read bytes to detect same-size rewrites.
                unpublished = True
                output = self.run(*args, "--force", "--", *sources, cwd=parent)
                summary = next(row for row in map(json.loads, output.splitlines()) if row.get("message_type") == "summary")
                if mount:
                    current = phone.folder()
                    if (current["grant"], current["source"]) != (mount["grant"], mount["source"]):
                        raise ValueError("The shared Android folder changed during the backup")
                self.run("tag", "--remove", stage_tag, "--add", TAG, summary["snapshot_id"])
                unpublished = False
                return dict(summary, snapshot_id=next(s["id"] for s in self.snapshots(phone.device)
                            if s.get("original", s["id"]) == summary["snapshot_id"]))
            finally:
                if kinds and staging.exists():
                    shutil.rmtree(staging)
                if unpublished:
                    with suppress(ValueError):
                        self.discard_pending(phone.device, stage_tag)

    def entries(self, phone, snap):
        self.snapshot(phone, snap)
        items = {}
        for line in self.run("ls", "--json", snap).splitlines():
            node = json.loads(line)
            if node.get("struct_type") != "node" or node.get("type") not in ("file", "dir"):
                continue
            path = relative(node["path"].removeprefix("/"))
            if path.parts[0] in (phone.files, phone.records):
                items[str(path)] = node["type"]
        return items

    @staticmethod
    def keep_counts(counts):
        if len(counts) != 4 or any(type(v) is not int or not 0 <= v <= 9999 for v in counts) or counts[0] < 1:
            raise ValueError("Keep at least one recent snapshot")
        return counts

    def retain(self, phone, counts):
        last, daily, weekly, monthly = self.keep_counts(counts)
        with locked(str(self.path)):
            self.run("forget", "--host", phone.device, "--tag", TAG, "--group-by", "host",
                     "--keep-last", str(last), "--keep-daily", str(daily), "--keep-weekly", str(weekly),
                     "--keep-monthly", str(monthly), "--prune")

    def restore(self, phone, snap, selected, destination=None):
        with locked(str(self.path)), locked(phone.device):
            row = self.snapshot(phone, snap)
            table = self.entries(phone, snap)
            if not selected or any(p not in table for p in selected):
                raise ValueError("Select files, folders, or record collections in this snapshot")
            paths = [p for p in table if any(p == s or p.startswith(s + "/") for s in selected)]
            mount = None
            if destination is None and any(p.split("/")[0] == phone.files for p in paths):
                mount = phone.folder(start=True, writing=True)
                if "tree-" + mount["source"] not in row["tags"]:
                    raise ValueError("Share the same Android folder that was backed up")
            root = Path(destination) if destination is not None else Path(mount["path"]) if mount else None
            if root and destination is not None and (root.resolve().is_relative_to(self.path) or self.path.is_relative_to(root.resolve())):
                raise ValueError("Choose a restore destination separate from the repository")
            fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW) if root else None
            restored = 0
            try:
                for path in paths:
                    prefix, *parts = relative(path).parts
                    if destination is None and prefix == phone.records:
                        if table[path] == "dir":
                            continue
                        kind = parts[0].removesuffix(".json") if len(parts) == 1 else ""
                        if kind not in RECORDS or parts[0] != kind + ".json":
                            raise ValueError("Unknown archived record collection")
                        with tempfile.TemporaryDirectory(dir=runtime() / "backups") as temp:
                            src = Path(temp) / "record"
                            with src.open("xb") as out:
                                self.run("dump", snap, "/" + path, out=out)
                            phone.restore_record(kind, src)
                    else:
                        if destination is not None:
                            parts.insert(0, "Folders" if prefix == phone.files else "Records")
                        if table[path] == "dir":
                            with child_dir(fd, parts):
                                pass
                            continue
                        with child_dir(fd, parts[:-1]) as directory:
                            name = ".phonebridge-" + uuid.uuid4().hex
                            try:
                                tmp = os.open(name, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600, dir_fd=directory)
                                with os.fdopen(tmp, "wb") as out:
                                    self.run("dump", snap, "/" + path, out=out)
                                    out.flush()
                                    os.fsync(out.fileno())
                                os.replace(name, parts[-1], src_dir_fd=directory, dst_dir_fd=directory)
                            finally:
                                with suppress(FileNotFoundError):
                                    os.unlink(name, dir_fd=directory)
                    restored += 1
            except (OSError, ValueError) as error:
                if restored:
                    raise ValueError(f"Restored {restored} items before the operation stopped. {error}") from error
                raise
            finally:
                if fd is not None:
                    os.close(fd)
            return restored
