"""Recognize saved phones and announce the paired PC using non-connectable BLE advertisements."""
import base64
import os
from pathlib import Path
import hashlib
import hmac
import json
import signal
import sys
import time

import dbus
import dbus.service
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

BLUEZ = "org.bluez"
ADAPTER = BLUEZ + ".Adapter1"
MANAGER = BLUEZ + ".LEAdvertisingManager1"
ADVERT = BLUEZ + ".LEAdvertisement1"
DEVICE = BLUEZ + ".Device1"
PROPS = "org.freedesktop.DBus.Properties"
OBJECTS = "org.freedesktop.DBus.ObjectManager"
SERVICE = "f1caa8e2-f633-44b9-9aa4-c9bcfdb1d9ab"
PATH = "/org/phonebridge/SharePresence"
DWELL = 1.8


def packet(key, owner, flags, slot):
    label = f"PhoneBridge files v1\nble/near/{owner}/{flags}/{slot}".encode()
    return bytes((1, flags)) + hmac.digest(key, label, hashlib.sha256)[:8]

def desktop_ready(key,slot):
    return b"\x02\x00"+hmac.digest(key,f"PhoneBridge files v1\nble/desktop-ready/{slot}".encode(),hashlib.sha256)[:8]

def desktop_join(key,slot):
    return b"\x03\x00"+hmac.digest(key,f"PhoneBridge files v1\nble/desktop-join/{slot}".encode(),hashlib.sha256)[:8]

def desktop_return(key,slot):
    return b"\x06\x00"+hmac.digest(key,f"PhoneBridge files v1\nble/desktop-return/{slot}".encode(),hashlib.sha256)[:8]

def ready_peer(data,keys,slot):
    if len(data)!=10 or data[:2] not in (b"\x02\x00",b"\x03\x00",b"\x06\x00"):return None
    expected=desktop_return if data[0]==6 else desktop_join if data[0]==3 else desktop_ready
    return next((peer for peer,key in keys.items() if any(hmac.compare_digest(data,expected(key,s)) for s in (slot-1,slot,slot+1))),None)


def owner_ack(key,announcement):
    value=base64.urlsafe_b64encode(announcement).rstrip(b"=")
    return b"\x05\x00"+hmac.digest(key,b"PhoneBridge files v1\nble/desktop-owner-ack/"+value,hashlib.sha256)[:8]

def owner_packet(now):
    # The per-user Wi-Fi worker writes only a short-lived authenticated radio
    # announcement, never the group passphrase. Other phones cannot act on it.
    try:
        until,encoded=(Path(os.environ['XDG_RUNTIME_DIR'])/'phonebridge/owner-announcement').read_text().split()
        data=bytes.fromhex(encoded)
        if 0<float(until)-now<=20 and len(data)==10 and data[0]&0xe0 in (0x80,0xa0,0xc0,0xe0):return data
    except (OSError,ValueError,KeyError):pass
    return None


class Beacon(dbus.service.Object):
    def __init__(self, bus):
        super().__init__(bus, PATH)
        self.data = b""

    @dbus.service.method(PROPS, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface):
        if interface != ADVERT:
            raise dbus.exceptions.DBusException("Unknown interface")
        return {"Type": dbus.String("broadcast"),
                "ServiceData": dbus.Dictionary({SERVICE: dbus.ByteArray(self.data)}, signature="sv")}

    @dbus.service.method(ADVERT, in_signature="", out_signature="")
    def Release(self):
        pass


class Radio:
    def __init__(self, bus, config, adapter, loop):
        self.loop = loop
        self.bus = bus
        self.path = str(adapter)
        proxy = bus.get_object(BLUEZ, adapter)
        self.manager = dbus.Interface(proxy, MANAGER)
        self.adapter = dbus.Interface(proxy, ADAPTER)
        self.beacon = Beacon(bus)
        self.owner = "pc/" + config["desktop"]
        self.keys = {peer: base64.urlsafe_b64decode(key + "=") for peer, key in config["peers"].items()}
        if not self.keys or any(len(key) != 32 for key in self.keys.values()):
            raise ValueError("Invalid discovery configuration")
        self.items = list(self.keys.values())
        self.active = self.changing = self.scanning = self.starting = False
        self.next_adv = self.retry_scan = 0
        self.index = 0
        self.seen = {}
        self.ready = {}
        self.joining = {}
        self.returning = {}
        self.last = None
        self.cache = {}
        self.slot = None
        bus.add_signal_receiver(self.changed, signal_name="PropertiesChanged", dbus_interface=PROPS,
                                bus_name=BLUEZ, path_keyword="path")
        bus.add_signal_receiver(self.added, signal_name="InterfacesAdded", dbus_interface=OBJECTS, bus_name=BLUEZ)
        bus.add_signal_receiver(self.bluez_changed, signal_name="NameOwnerChanged",
                                dbus_interface="org.freedesktop.DBus", arg0=BLUEZ)

    def report(self):
        state = (self.active, self.scanning, tuple(sorted(self.seen)), tuple(sorted(self.ready)), tuple(sorted(self.joining)), tuple(sorted(self.returning)))
        if self.last != state:
            self.last = state
            print(json.dumps({"advertising": self.active, "scanning": self.scanning, "nearby": state[2], "ready":state[3],"joining":state[4],"returning":state[5]}), flush=True)

    def bluez_changed(self, name, old, new):
        if old:
            self.loop.quit()

    def added(self, path, interfaces):
        if DEVICE in interfaces:
            self.changed(DEVICE, interfaces[DEVICE], [], path)

    def changed(self, interface, properties, invalidated, path):
        if str(path) == self.path and interface == ADAPTER and properties.get("Powered") == False:
            self.loop.quit()
        if interface != DEVICE or not str(path).startswith(self.path + "/"):
            return
        data = bytes(properties.get("ServiceData", {}).get(SERVICE, ()))
        if len(data)==10 and data[:2]==b"\x05\x00":
            announced=owner_packet(time.monotonic())
            if announced and any(hmac.compare_digest(data,owner_ack(key,announced)) for key in self.keys.values()):
                path=Path(os.environ['XDG_RUNTIME_DIR'])/'phonebridge/owner-ack';tmp=path.with_suffix('.tmp')
                tmp.write_text(data.hex());tmp.replace(path)
            return
        if data[:2] in (b"\x02\x00",b"\x03\x00",b"\x06\x00"):
            peer=ready_peer(data,self.keys,int(time.time())//10)
            if peer:
                if data[0]==6:self.returning[peer]=time.monotonic()+10
                if data[0]==3:self.joining[peer]=time.monotonic()+7
                else:self.joining.pop(peer,None)
                self.ready[peer]=time.monotonic()+7
                self.seen[peer]=time.monotonic()+24
                self.report()
            return
        if len(data) != 10 or data[0] != 1 or data[1] & 127 > 31:
            return
        slot = int(time.time()) // 180
        if slot != self.slot or len(self.cache) > 256:
            self.cache.clear()
            self.slot = slot
        if data not in self.cache:
            self.cache[data] = next((peer for peer, key in self.keys.items()
                                    if any(hmac.compare_digest(packet(key, "paired-phone", data[1], window), data)
                                           for window in (slot-1, slot, slot+1))), None)
        peer = self.cache[data]
        if peer is not None:
            self.ready.pop(peer,None)
            self.joining.pop(peer,None)
            self.seen[peer] = time.monotonic() + max(24, 2 * DWELL * (1 << (data[1] & 127)) + 6)
            self.report()

    def start_scan(self):
        self.starting = True
        def fail(_):
            self.starting = False
            self.retry_scan = time.monotonic() + 10
        def started():
            self.starting = False
            self.scanning = True
            self.report()
        def filtered():
            self.adapter.StartDiscovery(reply_handler=started, error_handler=fail)
        self.adapter.SetDiscoveryFilter(dbus.Dictionary({"Transport": "le", "DuplicateData": dbus.Boolean(True)},
                                        signature="sv"), reply_handler=filtered, error_handler=fail)

    def advertise(self, data):
        self.changing = True
        def fail(_):
            self.active = self.changing = False
            self.next_adv = time.monotonic() + 6
            self.report()
        def registered():
            self.active = True
            self.changing = False
            self.index = (self.index + 1) % len(self.items)
            self.next_adv = time.monotonic() + DWELL
            self.report()
        def register():
            self.beacon.data = data
            self.manager.RegisterAdvertisement(dbus.ObjectPath(PATH), dbus.Dictionary({}, signature="sv"),
                                               reply_handler=registered, error_handler=fail)
        if self.active:
            self.manager.UnregisterAdvertisement(dbus.ObjectPath(PATH), reply_handler=register, error_handler=fail)
        else:
            register()

    def tick(self):
        now = time.monotonic()
        if not self.scanning and not self.starting and now >= self.retry_scan:
            self.start_scan()
        owner=owner_packet(now)
        if not self.changing and (now >= self.next_adv or (owner and owner!=self.beacon.data)):
            flags = (len(self.items) - 1).bit_length()
            data = owner or packet(self.items[self.index], self.owner, flags, int(time.time()) // 180)
            if not self.active or data != self.beacon.data:
                self.advertise(data)
        self.seen = {key: expiry for key, expiry in self.seen.items() if expiry > now}
        self.returning = {key: expiry for key, expiry in self.returning.items() if expiry > now}
        self.joining = {key: expiry for key, expiry in self.joining.items() if expiry > now}
        self.ready = {key: expiry for key, expiry in self.ready.items() if expiry > now}
        self.report()
        return True


def main():
    config = json.loads(sys.stdin.readline())
    DBusGMainLoop(set_as_default=True)
    bus = dbus.SystemBus()
    objects = dbus.Interface(bus.get_object(BLUEZ, "/"), OBJECTS).GetManagedObjects()
    adapter = next((path for path, interfaces in objects.items()
                    if MANAGER in interfaces and interfaces.get(ADAPTER, {}).get("Powered")), None)
    if adapter is None:
        return
    loop = GLib.MainLoop()
    radio = Radio(bus, config, adapter, loop)
    GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGTERM, lambda: loop.quit())
    GLib.timeout_add(500, radio.tick)
    radio.tick()
    loop.run()


if __name__ == "__main__":
    main()
