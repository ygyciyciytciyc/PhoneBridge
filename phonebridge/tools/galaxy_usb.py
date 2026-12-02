"""Select only the Galaxy S26 Ultra advertised on a physical USB ADB transport."""
import os
import subprocess


def select_serial(devices, selected=None):
    candidates = []
    for line in devices.splitlines():
        fields = line.split()
        if len(fields) < 3 or fields[1] != "device":
            continue
        attributes = dict(field.split(":",1) for field in fields[2:] if ":" in field)
        if attributes.get("usb") and attributes.get("model","").replace("_","-")=="SM-S948B":
            if not selected or fields[0]==selected:
                candidates.append(fields[0])
    if len(candidates)!=1:
        raise ValueError("Select one authorized USB Galaxy S26 Ultra. If several are attached, set ANDROID_SERIAL to the intended Galaxy.")
    return candidates[0]


def usb_serial():
    devices = subprocess.check_output(["adb","devices","-l"], text=True, timeout=8)
    serial = select_serial(devices,os.environ.get("ANDROID_SERIAL"))
    model = subprocess.check_output(["adb","-s",serial,"shell","getprop","ro.product.model"],text=True,timeout=8).strip()
    if model!="SM-S948B":
        raise ValueError("USB handset model did not match the advertised Galaxy.")
    return serial


if __name__=="__main__":
    try:
        print(usb_serial())
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error))
