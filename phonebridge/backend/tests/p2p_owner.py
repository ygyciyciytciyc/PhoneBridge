"""Driver and chooser regressions with no physical networking or user data."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
import wifi_p2p as wifi
import group_owner as group

class OwnerTests(unittest.TestCase):
    def test_owner_requires_radio_role_and_address(self):
        for role,local,prefix,expected in [("P2P-client","10.77.42.1",29,"client"),("P2P-GO","10.77.42.1",29,"ready"),
                                         ("P2P-GO","10.77.42.1",24,"pending"),("managed","10.77.42.1",29,"pending")]:
            def cmd(*args,**unused):
                if "GENERAL.CON-UUID" in args:return "matched"
                if "GENERAL.IP-IFACE" in args:return "p2p-test"
                if args[0]=="iw":return "\ttype "+role
                return json.dumps([{"addr_info":[{"local":local,"prefixlen":prefix}]}])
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
            with tempfile.TemporaryDirectory() as temp,patch.object(wifi,"STATE",Path(temp)),patch.object(wifi,"group_state",return_value="client"):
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
if __name__=="__main__":unittest.main()
