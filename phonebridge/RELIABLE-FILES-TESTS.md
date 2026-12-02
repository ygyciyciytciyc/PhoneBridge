# Reliable file sharing

Companion 1.4 and standalone Share 1.3 support retrying interrupted deliveries, skipping identical files, pairing phones by QR and choosing a destination for each extension. The Phone dialer and the Quickshell call controls are unchanged. See [the file-sharing guide](FILE-SHARING.md#resume-duplicates-and-receiving-folders) for setup.

## The 10 GB test

On 2 December 2026, a Galaxy S24 FE generated **10,000,000,000 bytes** on its own storage and sent them to a Galaxy S26 Ultra. The S24 FE hosted the Wi-Fi Direct group. Both phones reported the interface `p2p-wlan0-0`. The S26 received the file in the background with Share closed. The test required zero reused bytes on each phone.

| Check | Result |
| --- | --- |
| Source SHA-256 on S24 FE | `673c90b57539b0ab8cd6bd9d7bfec1d0a1c29f9fbaccc4bef350a4377b7bd1a8` |
| Saved file reopened and hashed on S26 Ultra | `673c90b57539b0ab8cd6bd9d7bfec1d0a1c29f9fbaccc4bef350a4377b7bd1a8` |
| Average receiver application payload rate | 878.4 Mbit/s |
| Average sender application payload rate | 878.3 Mbit/s |
| Destination of the generated .bin file | Downloads |
| Cleanup | Both generated copies were removed after verification |

The app rates cover about 91 seconds of payload transfer. Generating the file, hashing the staged selection, forming the group and independently reopening the received file take additional time. USB carried test commands and results.

## Interruption and duplicate checks

A separate 16 MiB file was cut off after the S26 wrote 524,288 bytes. A new authenticated transfer requested offset 524,288. Exactly 16,252,928 additional payload bytes crossed the Wi-Fi Direct connection. The S26 verified the completed file. A third offer of that file transferred zero payload bytes. The two devices reported matching offsets and counters.

Physical Android storage tests confirmed the partial row was pending in `Download/PhoneBridge/`. A PNG arrived under DCIM, plain text under Documents, and a binary file under Downloads. A custom extension rule routed another file to Documents. Files with the same name and different data survived as separate files. A same-size edit invalidated a previously indexed copy. A matching file from the earlier PhoneBridge downloads folder was recognized.

The saved-device Bluetooth file option also delivered a generated file in the reverse direction, from S26 to S24 FE. Both hashes matched and the existing infrastructure Wi-Fi connection stayed up.

## QR check

The two physical Android Keystores completed an invitation, reply and final confirmation. An independent decoder read each phone-generated QR bitmap, and a modified challenge was rejected. The QR screen and folder controls were inspected on the S26. The automated test decoded the rendered images. A person aiming one phone's camera at the other was not part of this test.

## Desktop verification

All nine desktop test groups passed. The authenticated desktop sender was checked against a partial offset and a completed-file skip. The Linux receiver was checked after interruption, after a duplicate offer and after an existing file was edited. Both desktop archives passed the repeatable installer and checksum checks.

The physical S26-to-PC Wi-Fi Direct call link was offline at the start of this work. A normal reconnect of the saved profile did not authenticate, so a new live desktop-to-phone round trip could not be verified. No call was placed. The phone-to-phone tests above used their own measured Wi-Fi Direct group.

## Run the hardware checks

Install the matching debug and test APKs on the two USB-connected phones. These commands expect the S24 FE to have standalone Share and the S26 Ultra to have Companion. Pair them in Share first. Background receiving, Bluetooth and notification permissions are needed for the background test. The tests temporarily select their transport and restore those preferences afterward.

```sh
python3 -B tools/verify_phone_qr.py
python3 -B tools/verify_phone_resume.py
python3 -B tools/verify_background_files.py --receiver s26 --wifi-direct --bytes 10000000000
```

Prepare at least 21 GB free on the sender for the source and staged copy. Allow extra space on the receiver if a custom folder requires copying between storage providers.
