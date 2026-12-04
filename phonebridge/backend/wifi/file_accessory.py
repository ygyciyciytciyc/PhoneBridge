"""Android Open Accessory bulk transport for the local PhoneBridge file listener."""
import argparse
import ctypes as C
import ctypes.util
import os
from pathlib import Path
import contextlib
import socket
import struct
import subprocess
import threading
import time

# One bulk transfer per frame. Stay below Android's 16 KiB accessory buffer.
FRAME = struct.Struct("!BII")
PAYLOAD = 16000
OPEN, DATA, CLOSE = 1, 2, 3


class UsbDevice:
    """Use the selected Linux usbfs descriptor. Never claim the debug interface."""
    def __init__(self, path):
        self.lib = C.CDLL(ctypes.util.find_library("usb-1.0") or "libusb-1.0.so.0")
        self.ctx, self.handle = C.c_void_p(), C.c_void_p()
        self.claimed = False
        bus = int((path/"busnum").read_text())
        device = int((path/"devnum").read_text())
        self.fd = os.open(f"/dev/bus/usb/{bus:03d}/{device:03d}", os.O_RDWR | os.O_CLOEXEC)
        try:
            self.check(self.lib.libusb_init(C.byref(self.ctx)))
            self.check(self.lib.libusb_wrap_sys_device(self.ctx, C.c_ssize_t(self.fd), C.byref(self.handle)))
        except BaseException:
            self.close()
            raise

    def check(self, code):
        if code == -7:
            raise TimeoutError("USB request timed out")
        if code < 0:
            self.lib.libusb_error_name.restype=C.c_char_p
            raise OSError(self.lib.libusb_error_name(code).decode())
        return code

    def control(self, direction, request, index, buf, size):
        return self.check(self.lib.libusb_control_transfer(self.handle, direction, request, 0, index, buf, size, 1500))

    def bulk(self, endpoint, buffer, length, timeout):
        actual = C.c_int()
        self.check(self.lib.libusb_bulk_transfer(self.handle, endpoint, buffer, length, C.byref(actual), timeout))
        return actual.value

    def close(self):
        if self.claimed:
            self.lib.libusb_release_interface(self.handle,0)
        if self.handle:
            self.lib.libusb_close(self.handle)
        if self.ctx:
            self.lib.libusb_exit(self.ctx)
        os.close(self.fd)


def connect_usb(port):
    devices = {p.name:p for p in Path("/sys/bus/usb/devices").iterdir()
               if (p/"idProduct").is_file() and (p/"bDeviceClass").read_text().strip() != "09"}
    if port is None:
        args = ["zenity","--list","--title=Choose the Android phone for USB files","--column=USB port","--column=Device"]
        for name, path in devices.items():
            label = (path/"product").read_text().strip() if (path/"product").exists() else name
            args += [name, label]
        choice = subprocess.run(args,capture_output=True,text=True)
        if choice.returncode:
            raise ValueError("USB connection cancelled")
        port = choice.stdout.strip()
    if port not in devices:
        raise ValueError("Choose a connected Android phone")
    path = devices[port]
    def accessory():
        try:
            return (path/"idVendor").read_text().strip()=="18d1" and (path/"idProduct").read_text().strip() in ("2d00","2d01")
        except OSError:
            return False
    if not accessory():
        dev = UsbDevice(path)
        try:
            result = C.create_string_buffer(2)
            if dev.control(0xc0,51,0,result,2)!=2 or int.from_bytes(result.raw,"little") not in (1,2):
                raise ValueError("Phone does not support USB accessory mode")
            for i, value in enumerate((b"PhoneBridge",b"File transfer",b"Paired desktop file transfer",b"1")):
                data=C.create_string_buffer(value)
                dev.control(0x40,52,i,data,len(data))
            dev.control(0x40,53,0,None,0)
        finally:
            dev.close()
        deadline = time.monotonic()+15
        while not accessory():
            if time.monotonic()>=deadline:
                raise ValueError("Phone did not enter USB accessory mode")
            time.sleep(.2)
    dev = UsbDevice(path)
    try:
        # Configuration 1, interface zero carries AOA on both 2d00 and 2d01.
        cfg = C.c_int()
        dev.check(dev.lib.libusb_get_configuration(dev.handle,C.byref(cfg)))
        if cfg.value != 1:
            dev.check(dev.lib.libusb_set_configuration(dev.handle,1))
        dev.check(dev.lib.libusb_claim_interface(dev.handle,0))
        dev.claimed = True
        interface = path / (path.name+":1.0")
        endpoints = [int((ep/"bEndpointAddress").read_text(),16) for ep in interface.glob("ep_*")
                     if int((ep/"bmAttributes").read_text(),16) & 3 == 2]
        return dev, next(ep for ep in endpoints if ep & 128), next(ep for ep in endpoints if not ep & 128)
    except BaseException:
        dev.close()
        raise


def bridge(dev, incoming, outgoing):
    lanes = {}
    write_lock, lane_lock = threading.Lock(), threading.Lock()
    stopping = threading.Event()

    def frame(kind, lane, data=b""):
        packet = FRAME.pack(kind,lane,len(data)) + data
        if len(packet) % 8 == 0:
            packet += bytes(1)  # End each USB transfer with a short bulk packet.
        with write_lock:
            if stopping.is_set():
                return
            if dev.bulk(outgoing, packet, len(packet), 5000) != len(packet):
                raise OSError("USB write interrupted")

    def read_socket(lane, sock):
        try:
            while data := sock.recv(PAYLOAD):
                frame(DATA, lane, data)
        except OSError:
            pass
        finally:
            with lane_lock:
                lanes.pop(lane,None)
            sock.close()
            with contextlib.suppress(OSError):
                frame(CLOSE,lane)

    print("USB connected. Open Sharing settings on the phone and choose Connect USB.",flush=True)
    buffer = C.create_string_buffer(16384)
    pending = bytearray()
    def read_packet():
        while True:
            if len(pending) >= FRAME.size:
                kind, lane, size = FRAME.unpack_from(pending)
                if size > PAYLOAD:
                    raise ValueError("Invalid USB file frame")
                end = FRAME.size + size
                padded = end + int(end % 8 == 0)
                if len(pending) >= padded:
                    data = bytes(pending[FRAME.size:end])
                    del pending[:padded]
                    return kind, lane, data
            try:
                count = dev.bulk(incoming, buffer, len(buffer), 1500)
                pending.extend(buffer.raw[:count])
            except TimeoutError:
                continue
    try:
        while True:
            kind, lane, data = read_packet()
            size = len(data)
            with lane_lock:
                sock = lanes.get(lane)
                if kind == OPEN and not size and not sock and len(lanes) < 12:
                    sock = socket.create_connection(("127.0.0.1",43892), timeout=5)
                    sock.settimeout(100)
                    lanes[lane] = sock
                    threading.Thread(target=read_socket,args=(lane,sock),daemon=True).start()
                    continue
            if kind == DATA and sock:
                try:
                    sock.sendall(data)
                except OSError:
                    frame(CLOSE,lane)
            elif kind == CLOSE and sock:
                with contextlib.suppress(OSError):
                    sock.shutdown(socket.SHUT_RDWR)
            elif kind == OPEN:
                frame(CLOSE,lane)
    finally:
        # Drain any in-flight bulk write before the caller releases the USB handle.
        with write_lock:
            stopping.set()
        with lane_lock:
            for sock in lanes.values():
                with contextlib.suppress(OSError):
                    sock.shutdown(socket.SHUT_RDWR)
                sock.close()


if __name__ == "__main__":
    try:
        parser=argparse.ArgumentParser()
        parser.add_argument("--usb-port",help="Physical USB port selected by the user")
        device, incoming, outgoing = connect_usb(parser.parse_args().usb_port)
        try:
            bridge(device, incoming, outgoing)
        finally:
            device.close()
    except (OSError, ValueError, KeyError, StopIteration, struct.error) as error:
        print(f"USB connection stopped. {str(error)[:110]}",flush=True)
        raise SystemExit(1)
