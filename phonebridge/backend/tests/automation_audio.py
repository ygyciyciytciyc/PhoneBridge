"""Exercise the shipped worker against real nodes and streams on the fixture's private PipeWire."""
import json
import os
from pathlib import Path
import subprocess
import time
import wave


def check(exe, env, root, stack, start, sources, sinks):
    def cmd(*args):
        return subprocess.check_output(args, env=env, text=True, timeout=3)

    def graph():
        return json.loads(cmd("pw-dump", "-N"))

    def wait(fn):
        end = time.monotonic() + 8
        last = None
        while time.monotonic() < end:
            last = fn()
            if last:
                return last
            time.sleep(.06)
        raise AssertionError(f"PipeWire condition timed out ({fn}, last {last})")

    def defaults():
        node = next(o for o in graph() if o["type"].endswith(":Metadata") and o.get("props", {}).get("metadata.name") == "default")
        data = {m["key"]:m.get("value") for m in node["metadata"] if m["subject"] == 0}
        return [data.get("default.configured.audio."+kind) for kind in ("sink","source")]

    def stream(name):
        for obj in graph():
            info = obj.get("info") or {}
            if info.get("props", {}).get("application.name") == name and info["props"].get("media.class") == "Stream/Output/Audio":
                for props in info.get("params", {}).get("Props", []):
                    if props.get("channelVolumes"):
                        return obj["id"], props["channelVolumes"]
        return None

    wavefile = root / "automation-silence.wav"
    with wave.open(str(wavefile),"wb") as w:
        w.setparams((2,2,8000,0,"NONE",""))
        w.writeframes(bytes(4 * 8000 * 75))

    def play(name):
        return start(name, ["pw-play","--properties",json.dumps({"application.name":name}),str(wavefile)])

    def set_volume(node, levels):
        cmd("pw-cli","set-param",str(node),"Props",json.dumps({"channelVolumes":levels}))

    def levels(name, expected):
        s = stream(name)
        return s is not None and len(s[1]) == len(expected) and all(abs(x-y)<.0001 for x,y in zip(s[1],expected))

    play("Selected")
    play("Unrelated")
    selected = wait(lambda: stream("Selected"))[0]
    wait(lambda: stream("Unrelated"))
    set_volume(selected, [.8, .4])
    wait(lambda: levels("Selected",[.8,.4]))
    untouched = stream("Unrelated")[1]
    cmd("pw-metadata","-n","default","0","default.configured.audio.sink",json.dumps({"name":sinks[0]}),"Spa:String:JSON")
    before = wait(lambda: defaults() if defaults()[0] == {"name":sinks[0]} else None)
    statefile = root / "audio.json"
    script = exe.parent / "automation_audio.py"

    def worker():
        p = subprocess.Popen(["/usr/bin/python3","-B",str(script),str(statefile)],env=env,stdin=subprocess.PIPE,stdout=subprocess.PIPE)
        def stop():
            if p.poll() is None:
                p.stdin.close()
                p.wait(5)
        stack.callback(stop)
        return p

    def send(p, policy):
        p.stdin.write(json.dumps(policy).encode()+b"\n")
        p.stdin.flush()

    p = worker()
    desired = {"output":sinks[1],"input":sources[1],"duck":{"Selected":25,"Later":50}}
    send(p, desired)
    wait(lambda: defaults() == [{"name":sinks[1]},{"name":sources[1]}] and levels("Selected",[.2,.1]))
    assert levels("Unrelated",untouched)
    play("Later")
    wait(lambda: levels("Later",[.5,.5]))
    set_volume(selected,[.45,.3])  # Manual change during the call.
    send(p,{**desired,"duck":{"Selected":10,"Later":25}})
    wait(lambda: levels("Later",[.25,.25]))
    send(p,{})
    wait(lambda: defaults() == before and levels("Later",[1,1]))
    assert levels("Selected",[.45,.3])
    wait(lambda: not statefile.exists())
    send(p,desired)
    wait(lambda: levels("Selected",[.1125,.075]))
    p.kill(); p.wait(3)
    assert statefile.exists()
    recovered = worker()
    wait(lambda: defaults()==before and levels("Selected",[.45,.3]) and levels("Later",[1,1]) and not statefile.exists())
    recovered.stdin.close()
    assert recovered.wait(4) == 0
