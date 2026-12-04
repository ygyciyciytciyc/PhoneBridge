"""Run local rules and real Lua/Fish interpreters against an authenticated phone fixture."""
import asyncio
import json
import tempfile
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import lan


async def run():
    with tempfile.TemporaryDirectory(prefix="phonebridge-automation-") as tmp:
        lab = lan.Lab(tmp)
        await lab.start()
        try:
            config = await lab.local("automation.get")
            assert config["rules"] == []
            scripts = Path(config["scripts"])
            (scripts / "ring.lua").write_text(
                'local f=assert(io.open("incoming.log","a")); f:write(os.getenv("PHONEBRIDGE_CALL_ID")," ",io.read("*l"),"\\n"); f:close()\n')
            (scripts / "finish.fish").write_text('echo "$PHONEBRIDGE_EVENT $PHONEBRIDGE_CALL_ID" >> finish.log\n')
            lua = {"type":"lua","file":"ring.lua"}
            fish = {"type":"fish","file":"finish.fish"}
            rules = {"rules":[{"on":"call.incoming","match":{"provider":"cellular"},"actions":[lua,{"type":"media.pause"},{"type":"audio.duck","application":"Fixture","percent":25}]},
                              {"on":"call.ended","actions":[fish]}, {"on":"call.lost","actions":[fish]}]}
            cli = await asyncio.create_subprocess_exec(str(lan.EXE.with_name("companionctl")), "--runtime-dir",
                str(lab.socket.parent), "automation.set", "-", stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)
            config_bytes = json.dumps(rules).encode()
            cli.stdin.write(config_bytes[:12]); await cli.stdin.drain()
            await asyncio.sleep(.02)
            stdout, _ = await cli.communicate(config_bytes[12:])
            assert cli.returncode == 0 and json.loads(stdout)["ok"]
            assert not (await lab.local("automation.set", {"rules":[{"on":"call.incoming","actions":[{"type":"lua","file":"../bad.lua"}]}]}))["ok"]
            assert (await lab.local("automation.get"))["rules"] == rules["rules"]
            await lab.stop()
            await lab.start()
            assert (await lab.local("automation.get"))["rules"] == rules["rules"]
            invite = parse_qs(urlparse((await lab.local("invite"))["url"]).query)
            await lab.attach(invite["key"][0])
            assert not await lab.packet("automation.set", {"rules":[]})
            assert await lab.packet("device.status", {"desktopMode":True})
            reader, writer = await lab.watch()
            record = {"id":"first","state":"RINGING","provider":"cellular","direction":"incoming","number":"+12025550196"}
            other = dict(record, id="second", state="WAITING")
            assert await lab.packet("call.incoming", record)
            assert (await lab.event(reader, "automation.script"))["ok"]
            assert await lab.packet("call.incoming", record)
            assert await lab.packet("call.snapshot", {"rows":[record, other, dict(record,id="protected",protected=True)]})
            assert (await lab.event(reader, "automation.script"))["ok"]
            assert await lab.packet("call.updated", dict(record,state="ACTIVE"))
            assert await lab.packet("call.snapshot", {"rows":[other]})
            assert (await lab.event(reader,"automation.script"))["trigger"] == "call.ended"
            effective = await lab.local("automation.get")
            assert effective["mediaPauseRequested"] and effective["audioPolicy"]["duck"] == {"Fixture":25}
            assert await lab.packet("call.ended", dict(record,state="DISCONNECTED"))
            assert not (await lab.local("contacts.edit", {}))["ok"]
            assert await lab.packet("device.capabilities", {"contactEditing":True,"smsDrafts":True})
            assert (await lab.command("contacts.edit", {"id":"fixture","name":"Edited"}))["ok"]
            assert (await lab.command("sms.compose", {"recipients":"+12025550194,+12025550195","body":"Fictional SMS"}))["ok"]
            await lab.ws.close()
            assert (await lab.event(reader,"automation.script"))["trigger"] == "call.lost"
            assert (await lab.local("automation.get"))["audioPolicy"] == {}
            lines = (scripts / "incoming.log").read_text().splitlines()
            assert [line.split(" ",1)[0] for line in lines] == ["first","second"], lines
            assert json.loads(lines[0].split(" ",1)[1])["call"]["number"] == record["number"]
            assert (scripts / "finish.log").read_text().splitlines() == ["call.ended first","call.lost second"]
            writer.close()
            await writer.wait_closed()
        finally:
            await lab.stop()
            lab.log.close()


if __name__ == "__main__":
    asyncio.run(run())
