"""Exercise native MIME offers on a private headless Wayland seat."""
import base64
import json
import os
from pathlib import Path
import select
import shutil
import subprocess as sp
import sys
import tempfile
import time
import uuid

worker = Path(sys.argv[1]).resolve()
sway = os.environ.get("PHONEBRIDGE_TEST_SWAY") or shutil.which("sway")
if not sway or not shutil.which("wl-copy") or not shutil.which("wl-paste"):
    print("Private clipboard test requires sway and wl-clipboard.")
    sys.exit(77)

with tempfile.TemporaryDirectory(prefix="pb-wayland-") as tmp:
    root = Path(tmp)
    env = os.environ.copy()
    for key in ("WAYLAND_DISPLAY", "DISPLAY", "SWAYSOCK", "I3SOCK", "DBUS_SESSION_BUS_ADDRESS"):
        env.pop(key, None)
    env.update(XDG_RUNTIME_DIR=tmp, WLR_BACKENDS="headless", WLR_RENDERER="pixman", WLR_LIBINPUT_NO_DEVICES="1")
    config = root / "sway.conf"
    config.write_text("xwayland disable\nseat seat0 fallback true\n")
    children = []
    def start(*args, **kwargs):
        proc = sp.Popen(args, env=env, **kwargs)
        children.append(proc)
        return proc
    def line(proc, limit=5):
        if not select.select([proc.stdout], [], [], limit)[0]:
            raise TimeoutError("Clipboard event timeout")
        return json.loads(proc.stdout.readline())
    def read():
        return json.loads(sp.check_output([worker, "read"], env=env, timeout=6))
    def outside(mime, data, *flags):
        p = start("wl-copy", "--foreground", "--type", mime, *flags, stdin=sp.PIPE)
        p.stdin.write(data)
        p.stdin.close()
    def publish(packet):
        current = str(uuid.uuid4())
        proc = start(worker, "copy", current, tmp, stdin=sp.PIPE, stdout=sp.PIPE)
        proc.stdin.write(json.dumps(packet).encode())
        proc.stdin.close()
        assert line(proc) == {"ready": True}
        return current
    try:
        compositor = start(sway, "-c", str(config), stdout=sp.DEVNULL, stderr=sp.DEVNULL)
        for _ in range(70):
            displays = list(p for p in root.glob("wayland-*") if p.is_socket())
            if displays:
                break
            assert compositor.poll() is None, "Private compositor exited"
            time.sleep(.1)
        env["WAYLAND_DISPLAY"] = str(displays[0])
        worker_env=dict(env, WAYLAND_DISPLAY=str(root/"missing-display"),PHONEBRIDGE_CLIPBOARD_DISPLAY=str(displays[0]))
        watch=sp.Popen([worker,"watch"],env=worker_env,stdout=sp.PIPE)
        children.append(watch)
        outside("text/plain;charset=utf-8", "Example Ω\n".encode())
        assert line(watch) == {"text": "Example Ω\n"}
        outside("text/html",b"<em>Markup only</em>")
        copied_html=line(watch)["clip"]
        assert copied_html == {"text":"Markup only","html":"<em>Markup only</em>"}, copied_html
        html = {"text":"Example", "html":"<b>Example</b>"}
        owner = publish({"clip":html})
        assert read() == {"clip":html,"text":"Example","owner":owner}
        assert sp.check_output(["wl-paste","--no-newline","--type","text/html"],env=env) == b"<b>Example</b>"
        assert not select.select([watch.stdout],[],[],.2)[0], "A received item echoed back"
        sample = bytes(range(256))*2600
        file = root / "PB synthetic.bin"
        file.write_bytes(sample)
        outside("text/uri-list", (file.as_uri()+"\r\n").encode())
        clips = line(watch)["clip"]["files"]
        assert clips[0]["name"] == file.name and base64.b64decode(clips[0]["data"]) == sample
        owner = publish({"clip":{"files":clips}})
        from urllib.parse import unquote,urlsplit
        uri = sp.check_output(["wl-paste","--no-newline","--type","text/uri-list"],env=env).decode().strip()
        assert Path(unquote(urlsplit(uri).path)).read_bytes() == sample
        assert owner in uri
        png = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a4R8AAAAASUVORK5CYII=")
        outside("image/png",png)
        image = line(watch)["clip"]
        assert image["image"] and base64.b64decode(image["files"][0]["data"]) == png
        owner = publish({"clip":image})
        assert sp.check_output(["wl-paste","--no-newline","--type","image/png"],env=env) == png
        sp.run([worker,"clear",str(uuid.uuid4())],env=env,check=True,timeout=4)
        assert read()["owner"] == owner
        sp.run([worker,"clear",owner],env=env,check=True,timeout=4)
        assert sp.run([worker,"read"],env=env,timeout=4).returncode != 0
        outside("text/plain",b"synthetic sensitive","--sensitive")
        assert not select.select([watch.stdout],[],[],.3)[0]
        assert sp.run([worker,"read"],env=env,timeout=4).returncode != 0
        outside("text/plain",b"x"*24577)
        assert not select.select([watch.stdout],[],[],.3)[0]
        print("PASS native Wayland text, formatted HTML, image, large file URI, limits, echo and ownership-aware clearing")
    finally:
        for proc in reversed(children):
            if proc.poll() is None: proc.terminate()
        for proc in children:
            try: proc.wait(timeout=2)
            except sp.TimeoutExpired: proc.kill()
