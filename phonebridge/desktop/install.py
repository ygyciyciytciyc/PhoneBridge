"""Install the user-level bridge and the scoped Quickshell integration with a rollback manifest."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

ROOT=Path(__file__).resolve().parent
PROJECT=ROOT.parent
CONFIG=Path(os.environ.get("XDG_CONFIG_HOME",Path.home()/".config"))
CALLS=CONFIG/"quickshell/CallApp"
UNIT=CONFIG/"systemd/user/phonebridge.service"
BACKUPS=PROJECT/"verification/desktop-backups"
BASE=["CallHub.qml","PhoneBook.qml","PhoneCompanion.qml","RingtoneAudio.qml"]
NEW={p.name:p for p in (ROOT/"widget").glob("*.qml")}
NEW["phonebridge_client.py"]=ROOT/"client.py"

def run(*a,**kw):return subprocess.run(a,check=True,**kw)
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None
def write(dst,src):
    dst.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=dst.parent,delete=False) as t:
        t.write(src); name=t.name
    os.chmod(name,dst.stat().st_mode & 0o777 if dst.exists() else 0o644);os.replace(name,dst)

def restore(folder,check=True):
    entries=json.loads((folder/"manifest.json").read_text())
    if check and any(sha(Path(e["dest"]))!=e["installed"] for e in entries):
        raise SystemExit("An installed file has changed. Inspect the backup before restoring.")
    subprocess.run(["systemctl","--user","disable","--now","phonebridge.service"],check=False)
    for e in entries:
        dest=Path(e["dest"])
        if e["backup"]:write(dest,(folder/e["backup"]).read_bytes())
        else:dest.unlink(missing_ok=True)
    run("systemctl","--user","daemon-reload")
    if any(Path(e["dest"])==UNIT and e["backup"] for e in entries):
        run("systemctl","--user","enable","--now","phonebridge.service")

def main():
    if len(sys.argv)==3 and sys.argv[1]=="restore":
        restore(Path(sys.argv[2]));return
    installer=PROJECT/"backend/install.py"
    if all((CALLS/name).is_file() for name in NEW) and "LivePhoneBridge {" in (CALLS/"CallHub.qml").read_text():
        run(sys.executable,"-B",installer)
        return
    if not (PROJECT/"backend/build/cachyos-companiond").is_file():raise SystemExit("Build the native companion before installing the widget.")

    with tempfile.TemporaryDirectory() as temp:
        stage=Path(temp)
        for name in BASE:shutil.copy2(CALLS/name,stage/name)
        patch=["patch","--batch","--forward","-s","-p1","-i",str(ROOT/"widget.patch")]
        result=subprocess.run(patch,cwd=stage,stdout=subprocess.DEVNULL)
        if result.returncode:
            known={name:set() for name in BASE}; baseline=None
            for manifest in sorted(BACKUPS.glob("*/manifest.json")):
                entries=json.loads(manifest.read_text())
                for entry in entries:
                    dest=Path(entry["dest"])
                    if dest.parent==CALLS and dest.name in known:known[dest.name].add(entry["installed"])
                folder=manifest.parent
                if baseline is None and all((folder/n).is_file() for n in BASE) and "LivePhoneBridge {" not in (folder/"CallHub.qml").read_text():
                    baseline=folder
            if baseline is None or any(sha(CALLS/n) not in known[n] for n in BASE):
                raise SystemExit("The phone widget has local edits. No files were changed.")
            for name in BASE:shutil.copy2(baseline/name,stage/name)
            run(*patch,cwd=stage)
        files={CALLS/n:(stage/n).read_bytes() for n in BASE}
        files.update({CALLS/n:p.read_bytes() for n,p in NEW.items()})
        existing=all(path.is_file() and path.read_bytes()==content for path,content in files.items())
        if not existing:
            folder=BACKUPS/time.strftime("%Y%m%d-%H%M%S");folder.mkdir(mode=0o700,parents=True,exist_ok=False)
            manifest=[]
            for dest,content in files.items():
                backup=dest.name if dest.exists() else None
                if backup:shutil.copy2(dest,folder/backup)
                manifest.append({"dest":str(dest),"backup":backup,"installed":hashlib.sha256(content).hexdigest()})
            (folder/"manifest.json").write_text(json.dumps(manifest,indent=2))
            try:
                # The hub is the entry point; all referenced types must exist first.
                for path,content in sorted(files.items(),key=lambda item:item[0].name=="CallHub.qml"):write(path,content)
                run(sys.executable,"-B",installer)
            except Exception:
                for entry in manifest:
                    dest=Path(entry["dest"])
                    if entry["backup"]:write(dest,(folder/entry["backup"]).read_bytes())
                    else:dest.unlink(missing_ok=True)
                raise
            print("Backup:",folder)
        else:
            run(sys.executable,"-B",installer)
if __name__=="__main__":main()
