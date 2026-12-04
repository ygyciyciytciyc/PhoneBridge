"""One-session Wi-Fi Direct association and mutually authenticated TLS signaling."""

import base64
from contextlib import contextmanager
from dataclasses import dataclass
import getpass
import hashlib
import hmac
import ipaddress
import json
import re
import secrets
import socket
import ssl
import struct
import subprocess
import time
import uuid

PORT = 41947
NM = "org.freedesktop.NetworkManager"
NM_PATH = "/org/freedesktop/NetworkManager"


def proof(code, value):
    return hmac.new(
        bytes.fromhex(code), ("PhoneBridge Webcam v1\n" + value).encode(), hashlib.sha256
    ).hexdigest()


@dataclass(frozen=True, repr=False)
class Invitation:
    code: str
    phone: str
    ssid: str
    password: str
    full: bool

    @classmethod
    def parse(cls, text, phone="192.168.49.1"):
        text = text.strip()
        if len(text) > 1600:
            raise ValueError("Connection details are too long.")
        full = text.startswith("PBW1.")
        if full:
            try:
                data = json.loads(base64.urlsafe_b64decode(text[5:] + "==="))
                if data["v"] != 1:
                    raise ValueError()
                code, phone, ssid, password = (data[k] for k in ("code", "ip", "ssid", "pass"))
                if not all(isinstance(v, str) for v in (code, phone, ssid, password)):
                    raise ValueError()
            except (ValueError, KeyError, TypeError) as e:
                raise ValueError("Paste connection details from the phone.") from e
        else:
            code = re.sub(r"[-\s]", "", text).lower()
        if not re.fullmatch(r"[a-f0-9]{24}", code):
            raise ValueError("Enter the six groups of four characters shown on the phone.")
        addr = ipaddress.IPv4Address(phone)
        if not any(
            addr in ipaddress.ip_network(n) for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
        ):
            raise ValueError("Enter the phone’s Wi-Fi Direct address.")
        if not full:
            tag = proof(code, "ssid")[:14].upper()
            ssid, password = "DIRECT-" + tag[:2] + "-PBCAM" + tag[2:], proof(code, "wifi")[:32]
        if not ssid.startswith("DIRECT-") or len(ssid.encode()) > 32 or any(ord(c) < 32 for c in ssid):
            raise ValueError("The phone did not supply a Wi-Fi Direct group.")
        if password and (not 8 <= len(password) <= 63 or not all(32 <= ord(c) < 127 for c in password)):
            raise ValueError("Invalid Wi-Fi Direct group credentials.")
        return cls(code, str(addr), ssid, password, full)


def command(*args, timeout=12):
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout).stdout.strip()


def route_to(invite):
    try:
        row = json.loads(command("ip", "-j", "-4", "route", "get", invite.phone))[0]
        iface, local = row["dev"], row["prefsrc"]
        if "gateway" in row or not re.fullmatch(r"[a-zA-Z0-9_.-]{1,15}", iface):
            return None
        info = command("iw", "dev", iface, "info")
        role = re.search(r"(?m)^\s*type (\S+)$", info)
        if not role or role[1] not in ("P2P-GO", "P2P-client", "managed"):
            return None
        station = role[1] != "P2P-GO"
        ssid = (
            re.search(r"(?m)^\s*SSID: (.+)$", command("iw", "dev", iface, "link"))
            if station
            else re.search(r"(?m)^\s*ssid (.+)$", info)
        )
        if not ssid or not ssid[1].startswith("DIRECT-") or (invite.full and ssid[1] != invite.ssid):
            return None
        return iface, local
    except (ValueError, KeyError, IndexError):
        return None


@contextmanager
def network(invite, stopped, notify):
    route = route_to(invite)
    if route:
        yield route
        return
    if not invite.password:
        raise RuntimeError("Join the existing Wi-Fi Direct group shown on the phone first.")
    from gi.repository import Gio, GLib

    stations = [
        s.rsplit(":", 1)[0]
        for s in command("nmcli", "-t", "-f", "DEVICE,TYPE", "device").splitlines()
        if s.endswith(":wifi")
    ]
    if len(stations) != 1:
        raise RuntimeError("Join the phone’s Wi-Fi Direct group on the intended wireless adapter first.")
    iface = stations[0]

    def current():
        return command("nmcli", "-g", "GENERAL.CON-UUID", "device", "show", iface)

    previous = current()
    if previous not in ("", "--"):
        uuid.UUID(previous)
    notify("Finding the phone’s Wi-Fi Direct group")
    deadline = time.monotonic() + 30
    while not stopped.is_set():
        scan = command(
            "nmcli",
            "--escape",
            "no",
            "-g",
            "SSID",
            "dev",
            "wifi",
            "list",
            "ifname",
            iface,
            "--rescan",
            "yes",
            timeout=16,
        )
        if invite.ssid in scan.splitlines():
            break
        if time.monotonic() >= deadline:
            raise RuntimeError(
                "Group unavailable. If the phone is reusing a group, paste its full connection details."
            )
        stopped.wait(1)
    if stopped.is_set():
        raise InterruptedError("Stopped")
    if previous != current():
        raise RuntimeError("The Wi-Fi connection changed before joining.")
    v = GLib.Variant
    bus = Gio.DBusConnection.new_for_address_sync(
        Gio.dbus_address_get_for_bus_sync(Gio.BusType.SYSTEM, None),
        Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
        None,
        None,
    )

    def call(name, params):
        return bus.call_sync(
            NM, NM_PATH, NM, name, params, None, Gio.DBusCallFlags.NONE, 12000, None
        ).unpack()

    profile = str(uuid.uuid4())
    prefix = invite.phone.rsplit(".", 1)[0]
    local = prefix + (".249" if invite.phone.endswith(".250") else ".250")
    props = {
        "connection": {
            "id": v("s", "PhoneBridge Webcam Direct"),
            "uuid": v("s", profile),
            "type": v("s", "802-11-wireless"),
            "interface-name": v("s", iface),
            "autoconnect": v("b", False),
            "permissions": v("as", ["user:" + getpass.getuser() + ":"]),
        },
        "802-11-wireless": {"ssid": v("ay", invite.ssid.encode()), "mode": v("s", "infrastructure")},
        "802-11-wireless-security": {"key-mgmt": v("s", "wpa-psk"), "psk": v("s", invite.password)},
        "ipv4": {
            "method": v("s", "manual"),
            "never-default": v("b", True),
            "address-data": v("aa{sv}", [{"address": v("s", local), "prefix": v("u", 32)}]),
            "route-data": v("aa{sv}", [{"dest": v("s", invite.phone), "prefix": v("u", 32)}]),
        },
        "ipv6": {"method": v("s", "disabled")},
    }
    active = None
    try:
        device = call("GetDeviceByIpIface", v("(s)", (iface,)))[0]
        options = {"persist": v("s", "volatile"), "bind-activation": v("s", "dbus-client")}
        _, active, _ = call(
            "AddAndActivateConnection2", v("(a{sa{sv}}ooa{sv})", (props, device, "/", options))
        )
        deadline = time.monotonic() + 36
        while not stopped.is_set():
            if current() == profile and route_to(invite) == (iface, local):
                yield iface, local
                return
            if time.monotonic() >= deadline:
                raise RuntimeError("Could not join the phone’s direct group.")
            stopped.wait(0.35)
        raise InterruptedError("Stopped")
    finally:
        if active:
            try:
                call("DeactivateConnection", v("(o)", (active,)))
            except GLib.Error:
                pass
        bus.close_sync(None)
        if active and previous not in ("", "--") and current() in ("", "--", profile):
            result = subprocess.run(
                ["nmcli", "--wait", "25", "connection", "up", "uuid", previous, "ifname", iface],
                capture_output=True,
                timeout=30,
            )
            if result.returncode and current() != previous:
                raise RuntimeError(
                    "Could not restore the previous Wi-Fi connection. Reconnect it in NetworkManager."
                )


def send(sock, message):
    data = json.dumps(message, separators=(",", ":")).encode()
    if not 1 <= len(data) <= 98304:
        raise ValueError("Signaling message too large.")
    sock.sendall(struct.pack(">I", len(data)) + data)


def read(sock):
    def exact(size):
        b = bytearray()
        while len(b) < size:
            part = sock.recv(size - len(b))
            if not part:
                raise ConnectionError("The phone ended the session.")
            b.extend(part)
        return b

    (size,) = struct.unpack(">I", exact(4))
    if not 1 <= size <= 98304:
        raise ValueError("Invalid signaling frame.")
    message = json.loads(exact(size))
    if not isinstance(message, dict):
        raise ValueError("Invalid signaling message.")
    if "error" in message:
        detail = message["error"]
        raise RuntimeError("Phone: " + (detail[:160] if isinstance(detail, str) else "Session failed."))
    return message


@contextmanager
def authenticated(invite, route):
    iface, local = route
    if route_to(invite) != route:
        raise RuntimeError("The Wi-Fi Direct route changed.")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    # The independently entered secret authenticates the negotiated certificate, including on first use.
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as raw:
        raw.settimeout(10)
        raw.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, iface.encode() + b"\0")
        raw.bind((local, 0))
        raw.connect((invite.phone, PORT))
        with ctx.wrap_socket(raw) as sock:
            pin = hashlib.sha256(sock.getpeercert(binary_form=True)).hexdigest()
            hello = secrets.token_hex(16)
            send(sock, {"hello": hello})
            response = read(sock)
            nonce = response.get("nonce", "")
            if not re.fullmatch(r"[0-9a-f]{32}", nonce):
                raise ValueError("Invalid phone challenge.")
            challenge = "\n" + pin + "\n" + hello + "\n" + nonce
            if not hmac.compare_digest(proof(invite.code, "phone" + challenge), response.get("proof", "")):
                raise ValueError("The session code did not authenticate this phone.")
            send(sock, {"proof": proof(invite.code, "desktop" + challenge)})
            sock.settimeout(27)
            yield sock
