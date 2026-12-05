"""Exercise a paired USB Galaxy against the production daemon on a separate, private Wayland seat."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import socket
import sqlite3
import subprocess as sp
import time
import uuid

from galaxy_usb import usb_serial

PKG = "dev.localworkbench.phonebridge"
TEST = PKG + ".test"
ACTIVITY = PKG + "/.ShareExperienceActivity"
SOURCE = TEST + "/" + PKG + ".share.ClipboardSourceFixture"
IME = PKG + "/.ClipboardKeyboard"
PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a4R8AAAAASUVORK5CYII="


def until(check, seconds, label):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = check()
        if value:
            return value
        time.sleep(.18)
    raise TimeoutError(label)


def verify(display, out):
    runtime = Path(os.environ["XDG_RUNTIME_DIR"])
    live = runtime / os.environ.get("WAYLAND_DISPLAY", "wayland-0")
    if not display.is_absolute() or not display.is_socket() or display.resolve() == live.resolve():
        raise ValueError("Provide the absolute socket of a private test compositor")
    out.mkdir(parents=True, exist_ok=True, mode=0o700)
    token = str(uuid.uuid4())
    marker = "PB-" + token
    serial = usb_serial()
    env = dict(os.environ, WAYLAND_DISPLAY=str(display))
    adb = ["adb", "-s", serial]
    def shell(*args, check=True):
        return sp.run([*adb,"shell",*args],capture_output=True,text=True,check=check,timeout=15).stdout.strip()
    def secure(key):
        return shell("settings","get","secure",key)
    def control(op, payload=None):
        with socket.socket(socket.AF_UNIX) as sock:
            sock.settimeout(10)
            sock.connect(str(runtime/"phonebridge/control.sock"))
            sock.sendall((json.dumps({"op":op,"payload":payload or {}})+"\n").encode())
            return json.loads(sock.makefile("rb").readline())
    def unit(*args):
        sp.run(["systemctl","--user",*args],check=True,timeout=24)
    def foreground():
        rows = shell("dumpsys","activity","activities").splitlines()
        return next((r for r in rows if "topResumedActivity=" in r),"")
    def own_screen():
        return ACTIVITY in foreground()
    device_path="cache/clipboard-qa-"+token
    def phase():
        return shell("run-as",PKG,"cat",device_path+"/phase",check=False)
    job=None
    def stage(name, seconds=45):
        def check():
            if job.poll() is not None:raise RuntimeError("Instrumentation ended early, see hardware.log")
            current=phase()
            if current=="restored":raise RuntimeError("Instrumentation restored settings early, see hardware.log")
            return current == name
        until(check,seconds,name)
        print(name,flush=True)
    def source(fmt):
        shell("am","start","-W","-f","0x10008000","-n",SOURCE,"--es","token",token,"--es","format",fmt)
        until(lambda: TEST+"/" in foreground(),5,"Test APK foreground")
    owners=[]
    def publish(mime,data):
        p=sp.Popen(["wl-copy","--foreground","--type",mime],env=env,stdin=sp.PIPE,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
        owners.append(p); p.stdin.write(data); p.stdin.close()
    helper=Path(__file__).resolve().parents[1]/"backend/build/phonebridge-clipboard"
    def sample():
        p=sp.run([helper,"read"],env=env,capture_output=True,timeout=8)
        return json.loads(p.stdout) if p.returncode==0 else {}
    flags=("default_input_method","enabled_input_methods","selected_input_method_subtype")
    previous={key:secure(key) for key in flags}
    conf=runtime/"systemd/user/phonebridge.service.d"/("clipboard-test-"+token+".conf")
    original_permission=None
    original_device=None
    test_log=None
    data=bytes(i%251 for i in range(660000))
    image=base64.b64decode(PNG)+token.encode()
    generated=out/(marker+"-desktop.bin")
    if control("status").get("activeCalls") or control("files.status").get("phase") in ("Sending","Receiving"):
        raise RuntimeError("Finish the active PhoneBridge call or transfer first")
    try:
        conf.parent.mkdir(parents=True,exist_ok=True)
        with conf.open("x") as f:f.write("[Service]\nEnvironment=PHONEBRIDGE_CLIPBOARD_DISPLAY="+str(display)+"\n")
        unit("daemon-reload");unit("restart","phonebridge.service")
        properties=sp.check_output(["systemctl","--user","show","phonebridge.service","-p","Environment","--value"],text=True)
        assert "PHONEBRIDGE_CLIPBOARD_DISPLAY="+str(display) in properties.split()
        shell("ime","enable",IME);shell("ime","set",IME)
        assert secure(flags[0])==IME
        test_log=(out/"hardware.log").open("w")
        target=PKG+".share.MultimediaClipboardDeviceTest#selectedKeyboardAndPairedDesktopExchangeGeneratedMedia"
        job=sp.Popen([*adb,"shell","am","instrument","-w","-r","-e","class",target,"-e","clipboardFixture",token,"-e","ordinaryKeyboard",str(previous[flags[0]]!=IME).lower(),
                      TEST+"/androidx.test.runner.AndroidJUnitRunner"],stdout=test_log,stderr=sp.STDOUT)
        stage("connect",35)
        until(lambda:control("status").get("connected"),65,"Physical Wi-Fi Direct reconnection")
        devices=control("clipboard.history",{"search":marker})["devices"]
        original_device=next(d["id"] for d in devices if d["connected"])
        original_permission=control("clipboard.status")["allowed"]
        assert control("clipboard.allow",{"enabled":True})["ok"]
        stage("source-sensitive")
        def baseline():
            value=sample()
            return value.get("text")==marker+" initial"
        until(baseline,10,"Synthetic Android baseline on the private display")
        source("sensitive")
        stage("source-html")
        assert baseline()
        source("html")
        stage("receive-image")
        print("Phone sample format",shell("run-as",PKG,"cat",device_path+"/device-kind"),flush=True)
        seen=set()
        def html_received():
            value=sample()
            text=value.get("text","")
            fmt=tuple(value.get("clip",{}))
            observation=(text==marker+" initial",text==marker+" from keyboard",fmt)
            if observation not in seen:
                seen.add(observation)
                print("Private clipboard baseline, generated HTML text, formats",observation,flush=True)
            markup=value.get("clip",{}).get("html","")
            return text==marker+" from keyboard" and marker in markup and "<b>" in markup.lower()
        until(html_received,15,"External Android HTML on private Wayland seat")
        publish("image/png",image)
        stage("receive-file")
        generated.write_bytes(data)
        publish("text/uri-list",(generated.as_uri()+"\r\n").encode())
        stage("source-file")
        source("file")
        stage("ordinary-keyboard")
        def file_received():
            files=sample().get("clip",{}).get("files",[])
            return len(files)==1 and files[0]["name"]==marker+".bin" and base64.b64decode(files[0]["data"])==data
        until(file_received,12,"Android file reference on private Wayland seat")
        ordinary=previous[flags[0]]!=IME
        if ordinary:
            shell("ime","set",previous[flags[0]])
            assert secure(flags[0])==previous[flags[0]]
            publish("text/plain;charset=utf-8",(marker+" regular keyboard").encode())
        stage("show-history")
        if TEST+"/" not in foreground():raise RuntimeError("Expected the clipboard source fixture")
        shell("input","keyevent","KEYCODE_BACK")
        until(own_screen,8,"PhoneBridge Share foreground")
        stage("ui-ready")
        labels=shell("run-as",PKG,"cat",device_path+"/hierarchy.txt")
        if marker not in labels:raise RuntimeError("Generated history missing from UI")
        (out/"phone-hierarchy.txt").write_text(labels+"\n")
        if not own_screen():raise RuntimeError("Share left the foreground")
        (out/"phone-history.png").write_bytes(sp.check_output([*adb,"exec-out","screencap","-p"],timeout=8))
        shell("run-as",PKG,"touch",device_path+"/ui-checked")
        job.wait(timeout=24);test_log.flush()
        if "OK (1 test)" not in (out/"hardware.log").read_text():raise RuntimeError("Physical test failed")
        record={"model":"Galaxy S26 Ultra","transport":control("status")["transport"],
                "phoneToDesktop":["plain text","formatted HTML from separate Android app","file URI"],
                "desktopToPhone":["image/png","file URI"],"fileBytes":len(data),"sensitiveCopySkipped":True,"backgroundReceiveWithOriginalKeyboard":ordinary,
                "fileSha256":hashlib.sha256(data).hexdigest(),"imageSha256":hashlib.sha256(image).hexdigest()}
    finally:
        if job and job.poll() is None:
            shell("run-as",PKG,"touch",device_path+"/ui-checked",check=False)
            try:job.wait(timeout=85)
            except sp.TimeoutExpired:job.terminate()
        if test_log:test_log.close()
        try:
            if original_permission is not None:
                assert control("clipboard.allow",{"enabled":original_permission,"device":original_device})["ok"]
            if generated.exists():generated.unlink()
            # Remove only exact synthetic rows, including the generated PNG whose native label is Clipboard.png.
            content={"files":[{"name":"Clipboard.png","mime":"image/png","data":base64.b64encode(image).decode()}],"image":True}
            digest=base64.urlsafe_b64encode(hashlib.sha256(json.dumps(content,separators=(",",":"),sort_keys=True).encode()).digest()).decode().rstrip("=")
            db=Path(os.environ.get("XDG_STATE_HOME",Path.home()/".local/state"))/"phonebridge/bridge.sqlite"
            with sqlite3.connect(db.as_uri()+"?mode=ro",uri=True) as conn:
                ids=conn.execute("select id from clipboard_entry where instr(title,?)>0 or digest=?",(marker,digest)).fetchall()
            for (item,) in ids:control("clipboard.edit",{"id":item,"remove":True})
        finally:
            for p in owners:
                if p.poll() is None:p.terminate()
            if secure(flags[0])!=previous[flags[0]]:shell("ime","set",previous[flags[0]])
            if IME not in previous[flags[1]] and IME in secure(flags[1]):shell("ime","disable",IME)
            for k in flags:
                if secure(k)!=previous[k]:
                    if previous[k]=="null":shell("settings","delete","secure",k)
                    else:shell("settings","put","secure",k,"'"+previous[k]+"'")
            assert all(secure(k)==previous[k] for k in flags),"Original keyboard configuration differs"
            if conf.exists():conf.unlink()
            unit("daemon-reload");unit("restart","phonebridge.service")
            shell("run-as",PKG,"rm","-rf",device_path,check=False)
            generated_dir="cache/filesystem-fixtures/"+token
            shell("run-as",TEST,"rm","-f",generated_dir+"/"+marker+".bin",check=False)
            shell("run-as",TEST,"rmdir",generated_dir,check=False)
    record["keyboardSettingsRestored"]=True
    (out/"hardware.json").write_text(json.dumps(record,indent=2)+"\n")
    print("Passed physical multimedia clipboard and restored keyboard settings.",flush=True)

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--display",required=True,type=Path)
    parser.add_argument("--output",required=True,type=Path)
    args=parser.parse_args()
    verify(args.display,args.output.resolve())
