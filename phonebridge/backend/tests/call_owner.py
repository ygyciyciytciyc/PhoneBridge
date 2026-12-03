"""Verify the production WirePlumber hook with two duplex handsets on a private audio server."""
import json
import subprocess as sp
import time


def check(exe, env, stack, sink, microphone):
    assert env["PHONEBRIDGE_VIRTUAL_TEST"] == "1"
    assert env["PULSE_SERVER"].startswith("unix:" + env["PIPEWIRE_RUNTIME_DIR"] + "/")
    selected, other = "02:00:00:00:00:01", "02:00:00:00:00:02"
    def launch(args, **kw):
        proc = sp.Popen(args, env=env, stdout=sp.DEVNULL, **kw)
        def finish():
            if proc.poll() is None: proc.terminate()
            try: proc.wait(2)
            except sp.TimeoutExpired: proc.kill(); proc.wait(2)
            if proc.stdin: proc.stdin.close()
        stack.callback(finish)
        return proc

    def stream(name, address, profile, capture=False, role="Communication"):
        props = {"node.name":name, "media.role":role, "node.dont-fallback":True, "node.linger":True,
                 "api.bluez5.profile":profile, "api.bluez5.address":address}
        launch(["pw-cat", "--record" if capture else "--playback", "--raw", "--rate", "48000",
                "--format", "s16", "--channels", "1", "--properties", json.dumps(props),
                "--target", microphone if capture else sink, "-"], stdin=sp.DEVNULL if capture else stack.enter_context(open("/dev/zero","rb")))
        return name

    def graph():
        objects = json.loads(sp.check_output(["pw-dump"],env=env, timeout=3))
        names = {r["id"]:r["info"]["props"].get("node.name","") for r in objects if r["type"].endswith(":Node")}
        links = set()
        for r in objects:
            if r["type"].endswith(":Link") and r["info"]["state"] in ("paused","active"):
                links.add((names.get(r["info"]["output-node-id"]),names.get(r["info"]["input-node-id"])))
        owners = [r["info"]["props"].get("application.name","") for r in objects if r["type"].endswith(":Client")]
        return set(names.values()), links, owners

    owner=None
    def expect(connected, disconnected, claim):
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            if claim and owner.poll() is not None: raise AssertionError(f"Private call owner exited: {owner.returncode}")
            nodes, links, owners = graph()
            all_streams = connected | disconnected
            linked = {n for a,b in links for n in (a,b) if n in all_streams}
            if all_streams <= nodes and linked == connected and any(x.startswith("phonebridge.call-owner.") for x in owners) == claim: return
            time.sleep(.04)
        raise AssertionError(f"Expected {connected} connected, {disconnected} waiting, claim={claim}. Nodes={nodes}, links={links}, owners={owners}")

    hfp = "headset-audio-gateway"
    wanted = {stream("bluez_input.02_00_00_00_00_01.0",selected,hfp),
              stream("bluez_output.02_00_00_00_00_01.1",selected,hfp,True)}
    competing = {stream("bluez_input.02_00_00_00_00_02.0",other,hfp),
                 stream("bluez_output.02_00_00_00_00_02.1",other,hfp,True)}
    unrelated = {stream("fixture.music",other,"a2dp-source",role="Music"),stream("fixture.ringtone","","",role="Notification"),
                 stream("fixture.meeting","",""),stream("fixture.earbud",other,"headset-head-unit",True)}
    expect(wanted | competing | unrelated, set(), False)
    owner = launch([exe,selected],stdin=sp.PIPE)
    def send(action):
        owner.stdin.write(action); owner.stdin.flush()
    send(b"+")
    expect(wanted | unrelated, competing, True)
    competing.add(stream("bluez_input.02_00_00_00_00_02.2",other,hfp))
    expect(wanted | unrelated, competing, True)
    send(b"-")
    expect(wanted | competing | unrelated, set(), False)
    send(b"+")
    expect(wanted | unrelated, competing, True)
    owner.kill();owner.wait(2)
    expect(wanted | competing | unrelated, set(), False)
    owner = launch([exe,other],stdin=sp.PIPE)
    send(b"+")
    expect(competing | unrelated, wanted, True)
    send(b"-")
    expect(wanted | competing | unrelated, set(), False)
    print("PASS competing playback and microphone kept off PC during selected call, including late arrivals. "
          "Selected audio, media, headset and ringtone retained their routes. Normal end and abrupt exit restored every stream.")
