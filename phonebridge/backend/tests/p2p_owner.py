"""Driver and chooser regressions with no physical networking or user data."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
import wifi_p2p as wifi
import group_owner as group

class OwnerTests(unittest.TestCase):
    def test_single_managed_station_uses_the_p2p_role(self):
        with patch.object(Path, "read_text", return_value="phy0"):
            with patch.object(wifi, "command", return_value="* #{ managed } <= 1, #{ P2P-client, P2P-GO } <= 16"):
                self.assertFalse(wifi.supports_second_station("p2p-dev-wlan0"))
            with patch.object(wifi, "command", return_value="* #{ managed, P2P-client } <= 2"):
                self.assertTrue(wifi.supports_second_station("p2p-dev-wlan0"))

    def test_automatic_station_keeps_existing_network(self):
        with patch.object(wifi, "command", side_effect=["profile", "100 (connected)"]), patch.object(wifi, "saved_secret") as lookup:
            self.assertFalse(wifi.idle_station_session("p2p-dev-wlan0", "fixture"))
            lookup.assert_not_called()

    def test_managed_owner_only_provisions_the_current_saved_activating_profile(self):
        iface="wlan9";mac="02:00:00:00:00:7A";ident=wifi.profile_id("p2p-dev-"+iface,mac)
        c=wifi.owner_credentials(bytes(range(32)));row=dict(c,managedPeer=mac)
        nm="wifi-p2p\n"+mac+"\nshared\n10.77.42.1/29"
        with patch.object(group,"run",side_effect=[ident,"50 (configuring)",nm]):
            self.assertEqual((c["ssid"],c["passphrase"]),group.managed_request(row,iface))
        for replies in (["unrelated"],[ident,"100 (connected)"],[ident,"50 (configuring)",nm.replace("shared","auto")]):
            with patch.object(group,"run",side_effect=replies),self.assertRaises(ValueError):group.managed_request(row,iface)
        for bad in (dict(row,managedPeer="bad"),dict(row,extra=True)):
            with patch.object(group,"run") as call,self.assertRaises(ValueError):group.managed_request(bad,iface)
            call.assert_not_called()

    def test_owner_frequency_is_authenticated_and_fits_legacy_advertising(self):
        value=wifi.owner_announcement(bytes(range(32)),2462,123456)
        self.assertEqual(value.hex(),"899e1d8f66bc82f37ae1");self.assertEqual(len(value),10)
        self.assertEqual(wifi.owner_announcement(bytes(range(32)),2462,123456,True).hex(),"a99e7b351c9b00642e82")
        self.assertNotEqual(value,wifi.owner_announcement(bytes(range(32)),2437,123456))
        with self.assertRaises(ValueError):wifi.owner_announcement(bytes(32),9000,123456)

    def test_owner_requires_radio_role_and_address(self):
        for role,local,prefix,expected in [("P2P-client","10.77.42.1",29,"client"),("P2P-GO","10.77.42.1",29,"ready"),
                                         ("P2P-GO","10.77.42.1",24,"pending"),("managed","10.77.42.1",29,"pending")]:
            def cmd(*args,**unused):
                if "GENERAL.CON-UUID" in args:return "matched"
                if "GENERAL.IP-IFACE" in args:return "p2p-test"
                if args[0]=="iw":return "\ttype "+role
                return json.dumps([{"flags":["UP"],"addr_info":[{"local":local,"prefixlen":prefix}]}])
            with self.subTest(role=role,prefix=prefix),patch.object(wifi,"command",side_effect=cmd):
                self.assertEqual(expected,wifi.group_state("p2p-dev-test","matched"))

    def test_only_exact_wrong_role_can_be_released(self):
        with patch.object(wifi,"command") as command:
            for role in ("other","pending","ready","down"):
                with patch.object(wifi,"group_state",return_value=role):
                    if role in ("ready","down"):self.assertEqual(wifi.prepare("x","saved"),role=="ready")
                    else:
                        with self.assertRaises(ValueError):wifi.prepare("x","saved")
            command.assert_not_called()
            with tempfile.TemporaryDirectory() as temp,patch.object(wifi,"STATE",Path(temp)),patch.object(wifi.time,"sleep"),patch.object(wifi,"group_state",side_effect=["client","client","down","down","down","down","client"]):
                self.assertFalse(wifi.prepare("p2p-dev-test","saved"))
                with self.assertRaises(ValueError):wifi.prepare("p2p-dev-test","saved")
                command.assert_called_once_with("nmcli","--wait","12","connection","down","uuid","saved")

    def test_picker_allows_time_cancellation_and_requires_a_choice(self):
        mac="02:00:00:00:00:01"
        with patch.object(wifi,"scan",return_value=[{"name":"--help","address":mac}]),patch.object(wifi,"command") as cmd:
            for reply,expected in [("",None),("other",None),(mac,mac)]:
                cmd.return_value=reply;self.assertEqual(expected,wifi.choose_peer("x"))
                self.assertIsNone(cmd.call_args.kwargs["timeout"]);self.assertIn("--",cmd.call_args.args)
        with patch("subprocess.run",side_effect=subprocess.TimeoutExpired(["private-device"],70)):
            with self.assertRaisesRegex(RuntimeError,"timed out") as e:wifi.command("nmcli")
            self.assertNotIn("private-device",str(e.exception))

    def test_refused_saved_owner_does_not_open_an_unattended_phone_prompt(self):
        import contextlib
        mac="02:00:00:00:00:01"
        with patch.object(wifi,"adapter_lock",return_value=contextlib.nullcontext()),patch.object(wifi,"prepare",return_value=False), \
             patch.object(wifi,"command",return_value="no"),patch.object(wifi,"scan",return_value=[{"address":mac}]),patch.object(wifi,"owner_session",return_value=False),patch.object(wifi,"activate") as wps:
            with self.assertRaisesRegex(ValueError,"chooser"):wifi.connect("p2p-test",mac,discover=True)
            wps.assert_not_called()
            wifi.connect("p2p-test",mac);wps.assert_called_once()

    def test_networkmanager_owns_managed_groups_and_only_invites_when_requested(self):
        import contextlib
        mac="02:00:00:00:00:01"
        with patch.object(wifi,"adapter_lock",return_value=contextlib.nullcontext()),patch.object(wifi,"prepare",return_value=False), \
             patch.object(wifi,"command",return_value="yes"),patch.object(wifi,"scan",return_value=[{"address":mac}]),patch.object(wifi,"owner_session") as raw,patch.object(wifi,"activate") as nm:
            wifi.connect("p2p-test",mac,discover=True);nm.assert_not_called()
            wifi.connect("p2p-test",mac,requested=True);nm.assert_called_once();raw.assert_not_called()

    def test_selected_phone_can_retry_once_after_owning_the_first_group(self):
        import contextlib
        mac="02:00:00:00:00:01"
        with patch.object(wifi,"adapter_lock",return_value=contextlib.nullcontext()),patch.object(wifi,"prepare",return_value=False) as prepare, \
             patch.object(wifi,"command",return_value="yes"),patch.object(wifi,"scan",return_value=[{"address":mac}]) as discover, \
             patch.object(wifi,"activate",side_effect=[wifi.PhoneOwnsGroup("wrong role"),None]) as activate:
            wifi.connect("p2p-test",mac,requested=True)
            self.assertEqual(2,prepare.call_count);self.assertEqual(2,activate.call_count);discover.assert_called_once()

    def test_pair_credentials_and_helper_schema(self):
        key=bytes(range(32));a=wifi.owner_credentials(key);b=wifi.owner_credentials(key[::-1])
        self.assertNotEqual(a,b);self.assertEqual((a["ssid"],a["passphrase"]),group.credentials(a))
        for bad in (dict(a,iface="eth0"),dict(a,ssid="home"),dict(a,passphrase=a["passphrase"]+"\nRUN"),{}):
            with self.assertRaises(ValueError):group.credentials(bad)

    def test_unrelated_radio_and_overlapping_routes_are_preserved(self):
        station={"wlan0":{"role":"managed","phy":"a"}}
        with patch.object(group,"radios",return_value=dict(station,p2p={"role":"P2P-client","phy":"a"})):
            with patch.object(group,"run",return_value="Connected to a device"):self.assertFalse(group.available("wlan0"))
            with patch.object(group,"run",side_effect=["Not connected.",'[{"addr_info":[]}]',"[]"]):self.assertTrue(group.available("wlan0"))
        with patch.object(group,"radios",return_value=station):
            for routes,ok in [([{"dst":"default"}],True),([{"dst":"10.77.42.0/24"}],False)]:
                with patch.object(group,"run",return_value=json.dumps(routes)):self.assertEqual(group.available("wlan0"),ok)

    def test_down_unaddressed_virtual_owner_is_left_alone(self):
        name="p2p-fixture-7";row=dict(ifname=name,operstate="DOWN",flags=["BROADCAST"],addr_info=[])
        for update,stations,ok in [({},"",True),({"flags":["UP"]},"",False),({"operstate":"UNKNOWN"},"",False),
                                  ({"addr_info":[{"family":"inet6"}]},"",False),({},"Station associated",False)]:
            with self.subTest(update=update,stations=stations),patch.object(group.Path,"stat",side_effect=FileNotFoundError),patch.object(group,"run",side_effect=[json.dumps([dict(row,**update)]),stations]):
                self.assertEqual(group.dormant_owner(name,{}),ok)
        with patch.object(group,"run") as run:
            self.assertFalse(group.dormant_owner(name,{"ssid":"active"}))
            self.assertFalse(group.dormant_owner("wlan0",{}));run.assert_not_called()
        with patch.object(group.Path,"stat",return_value=True):
            self.assertFalse(group.dormant_owner(name,{}))

    def test_explicit_stale_address_recovery_is_scoped_to_the_original_interface(self):
        name="p2p-fixture-7";row=dict(ifname=name,operstate="DOWN",flags=[],addr_info=[dict(family="inet",local="10.77.42.1",prefixlen=29)])
        with patch.object(group,"radios",return_value={name:dict(role="P2P-GO")}),patch.object(group.Path,"stat",side_effect=FileNotFoundError):
            for idx,update,ok in [(4,{},True),(5,{},False),(4,{"flags":["UP"]},False),(4,{"addr_info":[]},False),
                                  (4,{"addr_info":row["addr_info"]+[dict(family="inet",local="10.77.42.3",prefixlen=29)]},False)]:
                with self.subTest(idx=idx,update=update),patch.object(group.socket,"if_nametoindex",return_value=idx),patch.object(group,"run",side_effect=[json.dumps([dict(row,**update)]),"",""]) as cmd:
                    if ok:
                        group.release_stale_address(name,4)
                        cmd.assert_called_with("/usr/bin/ip","-4","address","del","10.77.42.1/29","dev",name)
                    else:
                        with self.assertRaises(ValueError):group.release_stale_address(name,4)
                        self.assertFalse(any("del" in c.args for c in cmd.call_args_list))

    def test_dhcp_dropping_privileges_never_prevents_group_cleanup(self):
        child=Mock();child.poll.return_value=None;child.terminate.side_effect=PermissionError
        group.stop_dhcp(child);child.terminate.assert_called_once();child.kill.assert_not_called()
if __name__=="__main__":unittest.main()
