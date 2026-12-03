import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'wifi'))
import phone_client as client

class DedicatedStation(unittest.TestCase):
    def test_only_the_two_peer_addresses_reserve_routes(self):
        for dst in ('192.168.49.1','192.168.49.250/32','192.168.49.248/29','192.168.0.0/16'):
            self.assertTrue(client.conflict([{'dst':dst}]))
        self.assertFalse(client.conflict([{'dst':'default'},{'dst':'192.168.49.2/32'},{'dst':'192.168.2.0/24'}]))
    def test_no_user_selected_interface_or_configuration(self):
        good={'ssid':'DIRECT-AB-PBPHABCDEF012345','passphrase':'Z'*43};self.assertEqual(tuple(good.values()),client.credentials(good))
        for bad in (dict(good,iface='wlan0'),dict(good,ssid='ordinary-wifi'),dict(good,ssid=good['ssid'].replace('PBPH','PBPC')),dict(good,passphrase='x\nctrl_interface=/tmp'),None):
            with self.assertRaises(ValueError):client.credentials(bad)
    def test_never_touches_an_existing_route(self):
        import socket
        a,b=socket.socketpair()
        with a,b,patch.object(client,'run',return_value='[{"dst":"192.168.49.0/24"}]') as call:
            a.sendall(json.dumps({'ssid':'DIRECT-AB-PBPHABCDEF012345','passphrase':'A'*43}).encode()+b'\n')
            with self.assertRaisesRegex(RuntimeError,'in use'):client.serve(b,'wlan0','/tmp')
            call.assert_called_once_with('/usr/bin/ip','-j','-4','route','show','table','all')
if __name__=='__main__':unittest.main()
