"""Direct AP policy fixtures. No selected interface is reconfigured."""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"wifi"))
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"tools"))
from galaxy_usb import select_serial
from direct_ap import radio_plans
from eht_ap import hostap_config, regulatory_country

HOSTAPD = os.environ.get("PHONEBRIDGE_HOSTAPD") or shutil.which("hostapd")

def band(index, freqs, eht=""):
    return f"\n Band {index}:\n   EHT Iftypes: {eht}\n   Frequencies:\n"+"".join(
        f"    * {mhz}.0 MHz [{channel}] (23.0 dBm) {flag}\n" for mhz,channel,flag in freqs)

HEADER = "Supported interface modes:\n * managed\n * AP\n"
FIVE = [(5180+20*i,36+4*i,"") for i in range(4)]
SIX = [(5955+20*i,1+4*i,"") for i in range(4)]
PROFILE = {"ssid":"PhoneBridge-123ABC","passphrase":"synthetic-fixture-only-123456"}

class RadioTests(unittest.TestCase):
    def test_usb_selection_excludes_lan_and_unrelated_phones(self):
        devices = """List of devices attached
other device usb:1-1 model:Other
one device usb:1-2 model:SM_S948B
10.0.0.2:5555 device model:SM_S948B
locked unauthorized usb:1-4 model:SM_S948B"""
        self.assertEqual(select_serial(devices),"one")
        with self.assertRaises(ValueError):
            select_serial(devices,"10.0.0.2:5555")
        two = devices+"\ntwo device usb:1-3 model:SM_S948B"
        with self.assertRaises(ValueError):
            select_serial(two)
        self.assertEqual(select_serial(two,"two"),"two")

    def test_receive_only_6ghz_falls_back_to_5ghz(self):
        radio = HEADER+band(1,FIVE)+band(2,[(f,c,"(no IR)") for f,c,_ in SIX])
        self.assertEqual(radio_plans(radio)[0],("a",36,80))
        self.assertEqual(radio_plans(radio,True),[])

    def test_replacement_prefers_eht_ap_on_permitted_band(self):
        radio = HEADER+band(1,FIVE,"managed, AP")+band(2,SIX,"AP, P2P-GO")
        self.assertEqual(radio_plans(radio,True)[:2],[("6GHz",5,80),("a",36,80)])
        self.assertEqual(radio_plans(HEADER+band(1,FIVE,"AP/VLAN")+band(2,SIX,"managed"),True),[])

    def test_missing_constituent_channel_or_width(self):
        radio = HEADER+band(1,FIVE[:3]+[(5240,48,"(radar detection)")],"AP")
        self.assertEqual(radio_plans(radio,True),[("a",36,20)])
        self.assertEqual(radio_plans(radio.replace(" * AP\n","")),[])

    def test_eht_is_explicit_and_credentials_cannot_inject_options(self):
        for plan,center in [(("a",36,80),42),(("6GHz",5,80),7),(("a",36,20),36)]:
            config = hostap_config(PROFILE,"pbtest0",plan,"DE","/run/fixture")
            self.assertIn("ieee80211be=1\n",config)
            self.assertIn("wpa_key_mgmt=SAE\n",config)
            self.assertIn("ieee80211w=2\n",config)
            self.assertIn(f"eht_oper_centr_freq_seg0_idx={center}\n",config)
            if plan[0]=="6GHz":
                self.assertIn("op_class=133\n",config)
        with self.assertRaises(ValueError):
            hostap_config(dict(PROFILE,ssid="x\ninterface=eno1"),"pbtest0",("a",36,80),"DE","/run/fixture")

    def test_regulatory_domain_is_taken_from_the_radio(self):
        self.assertEqual(regulatory_country("phy2","global\ncountry US: DFS-FCC\nphy#2 (self-managed)\ncountry DE: DFS-ETSI\n"),"DE")
        with self.assertRaises(ValueError):
            regulatory_country("phy0","global\ncountry 00: DFS-UNSET\n")

    @unittest.skipUnless(HOSTAPD, "system hostapd parser is optional on Wi-Fi 6")
    def test_distribution_parser_accepts_5_and_6_ghz_eht(self):
        self.assertFalse(Path("/sys/class/net/pbfixture0").exists())
        with tempfile.TemporaryDirectory() as work:
            for plan in [("a",36,80),("6GHz",5,80),("a",36,20)]:
                path = Path(work)/"synthetic.conf"
                path.write_text(hostap_config(PROFILE,"pbfixture0",plan,"DE",work))
                result = subprocess.run([HOSTAPD,str(path)],capture_output=True,text=True,timeout=5)
                diagnostic = result.stdout+result.stderr
                self.assertNotEqual(result.returncode,0)
                self.assertIn("pbfixture0",diagnostic)
                self.assertNotIn("errors found in configuration file",diagnostic)
                self.assertNotIn("unknown configuration item",diagnostic)
                self.assertIn("driver initialization failed",diagnostic)

if __name__=="__main__":
    unittest.main()
