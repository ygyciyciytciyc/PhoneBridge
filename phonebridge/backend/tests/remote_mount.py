"""Mount a synthetic paired phone through the real Linux kernel and the daemon's private IPC."""
import asyncio
import base64
import errno
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import uuid
from urllib.parse import parse_qs, urlparse

import lan


class Phone:
    def __init__(self, path):
        self.root = path
        self.grant = str(uuid.uuid4())
        self.descriptors = {}
        self.last = 0
        self.reads = []
        self.edit = True

    def close(self):
        for fd in self.descriptors.values():
            os.close(fd)
        self.descriptors.clear()

    def handle(self, p):
        assert self.grant == p["grant"]
        op = p["op"]
        path = self.root / p.get("path", "").lstrip("/")
        assert path.resolve().is_relative_to(self.root)
        if op == "stat":
            st = path.stat()
            return dict(size=st.st_size, mtime=st.st_mtime_ns // 10**6, dir=path.is_dir(), write=self.edit)
        if op == "space":
            st = os.statvfs(self.root)
            return dict(block=st.f_frsize, blocks=st.f_blocks, free=st.f_bfree, available=st.f_bavail)
        if op == "list":
            start = p["start"]
            names = sorted(x.name for x in path.iterdir())
            stop = min(start + 3, len(names))
            return dict(names=names[start:stop], cookies=list(range(start + 1, stop + 1)), next=stop if stop < len(names) else -1)
        if op in ("open", "create"):
            flags = os.O_RDWR if p["write"] else os.O_RDONLY
            if op == "create":
                flags |= os.O_CREAT | os.O_EXCL
            if p["truncate"]:
                flags |= os.O_TRUNC
            self.last += 1
            self.descriptors[self.last] = os.open(path, flags, 0o600)
            return {"handle": self.last}
        if op == "mkdir":
            path.mkdir()
        elif op == "rename":
            target = self.root / p["to"].lstrip("/")
            assert target.resolve().is_relative_to(self.root)
            if p["noReplace"] and target.exists():
                raise FileExistsError(errno.EEXIST, "exists")
            path.replace(target)
        elif op == "rmdir":
            path.rmdir()
        elif op == "unlink":
            path.unlink()
        else:
            h = p.get("handle", 0)
            if op == "truncate" and not h:
                os.truncate(path, p["offset"])
                return {}
            if h not in self.descriptors:
                return {"errno": errno.ESTALE}
            fd = self.descriptors[h]
            if op == "read":
                st = os.fstat(fd)
                v = str((st.st_size, st.st_mtime_ns, st.st_ctime_ns))
                self.reads.append((p["offset"], p["length"], bool(p.get("version"))))
                if p.get("version") == v:
                    return {"unchanged": True}
                data = os.pread(fd, p["length"], p["offset"])
                return {"data": base64.b64encode(data).decode(), "version": v}
            if op == "write":
                return {"count": os.pwrite(fd, base64.b64decode(p["data"]), p["offset"])}
            if op == "truncate":
                os.ftruncate(fd, p["offset"])
            elif op == "fsync":
                os.fsync(fd)
            elif op == "close":
                os.close(self.descriptors.pop(h))
            else:
                raise AssertionError(op)
        return {}

    async def serve(self, ws):
        async for message in ws:
            m = json.loads(message)
            if m["type"] == "fs.release":
                self.close()
            if m["type"] != "fs.request":
                continue
            p = m["payload"]
            try:
                result = self.handle(p)
            except OSError as e:
                result = {"errno": e.errno}
            await ws.send(json.dumps(lan.frame("fs.result", {"ref": p["ref"], **result})))

    async def announce(self, lab):
        await lab.ws.send(json.dumps(lan.frame("fs.export", {"name": "Fixture", "grant": self.grant, "edit": self.edit})))


async def run():
    with tempfile.TemporaryDirectory(prefix="phonebridge-fuse-") as tmp:
        lab = lan.Lab(tmp)
        source = Path(tmp) / "documents"
        source.mkdir()
        phone = Phone(source)
        sample = bytes(range(251)) * 3000
        (source / "movie.bin").write_bytes(sample)
        for i in range(12):
            (source / f"note {i} Ω").touch()
        await lab.start()
        server = None
        async def state(pred):
            for _ in range(100):
                s = await lab.local("files.mount.status")
                if pred(s):
                    return s
                await asyncio.sleep(.035)
            raise AssertionError(s)
        try:
            assert not (await lab.local("files.mount.start"))["ok"]
            invite = parse_qs(urlparse((await lab.local("invite"))["url"]).query)["key"][0]
            await lab.attach(invite)
            await phone.announce(lab)
            server = asyncio.create_task(phone.serve(lab.ws))
            await state(lambda s: s["available"])
            assert not (await lab.local("files.mount.cache", {"mib": -1}))["ok"]
            assert (await lab.local("files.mount.cache", {"mib": 16}))["ok"]
            started = await lab.local("files.mount.start")
            assert started["ok"], started
            mount = Path(started["path"])
            assert (await lab.local("files.mount.start"))["path"] == str(mount)
            assert await asyncio.to_thread(os.path.ismount, mount)
            def use_mount():
                assert {p.name for p in mount.iterdir()} == {p.name for p in source.iterdir()}
                assert os.statvfs(mount).f_blocks > 0
                fd = os.open(mount / "movie.bin", os.O_RDONLY)
                pos = 300_003
                assert os.pread(fd, 71, pos) == sample[pos:pos + 71]
                assert os.pread(fd, 29, pos + 9) == sample[pos + 9:pos + 38]
                assert phone.reads[-1][-1] and all(n <= 65536 for _, n, _ in phone.reads)
                with (source / "movie.bin").open("r+b") as f:
                    f.seek(pos); f.write(b"changed")
                assert os.pread(fd, 7, pos) == b"changed"
                (mount / "folder").mkdir()
                shutil.copyfile(mount / "movie.bin", mount / "copy")
                (mount / "copy").rename(mount / "folder" / "copy")
                (mount / "edited").write_bytes(b"old")
                (mount / "temp").write_bytes(b"new")
                os.replace(mount / "temp", mount / "edited")
                with (mount / "edited").open("r+b", buffering=0) as f:
                    f.seek(9); f.write(b"!"); f.truncate(8); os.fsync(f.fileno())
                assert (source / "edited").read_bytes() == b"new" + bytes(5)
                assert (source / "folder/copy").read_bytes() == (source / "movie.bin").read_bytes()
                (mount / "folder/copy").unlink(); (mount / "folder").rmdir()
                return fd
            fd = await asyncio.to_thread(use_mount)
            assert (await lab.local("files.mount.cache", {"mib": 0}))["ok"]
            await asyncio.to_thread(os.pread, fd, 31, 250000)
            await asyncio.to_thread(os.pread, fd, 13, 250005)
            assert phone.reads[-1] == (250005, 13, False)
            await lab.ws.close(); await server; phone.close()
            await state(lambda s: s["mounted"] and not s["online"])
            def denied(fn, *args):
                try:
                    fn(*args)
                    raise AssertionError("Unexpected filesystem access")
                except OSError as e:
                    assert e.errno in (errno.ENOTCONN, errno.ESTALE, errno.EACCES, errno.EROFS), e
            await asyncio.to_thread(denied, os.pread, fd, 17, 0)
            await lab.attach()
            phone.edit = False
            await phone.announce(lab)
            server = asyncio.create_task(phone.serve(lab.ws))
            await state(lambda s: s["mounted"] and s["online"])
            await asyncio.to_thread(denied, os.pread, fd, 17, 0)
            await asyncio.to_thread(os.close, fd)
            assert await asyncio.to_thread((mount / "edited").read_bytes) == b"new" + bytes(5)
            await asyncio.to_thread(denied, (mount / "edited").write_bytes, b"wrong")
            await lab.ws.send(json.dumps(lan.frame("fs.export", {})))
            await state(lambda s: not s["mounted"] and not s["available"])
            assert not await asyncio.to_thread(os.path.ismount, mount)
            print("FUSE kernel mount, paged browsing, seeking, validated cache, editing, copy/move, reconnect and revocation passed.")
        finally:
            await lab.stop()
            if server:
                await asyncio.gather(server, return_exceptions=True)
            phone.close()


if __name__ == "__main__":
    if not os.access("/dev/fuse", os.R_OK | os.W_OK) or not shutil.which("fusermount3"):
        print("A user-accessible /dev/fuse and fusermount3 are required")
        sys.exit(77)
    asyncio.run(run())
