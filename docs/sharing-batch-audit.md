# File sharing audit, 2 December 2026

The reported failures involved two different paths. The old desktop screenshot shows Zenity waiting for a phone selection for 70 seconds. At the time of this audit, the installed picker already allowed the user to take as long as needed. The checkout now includes that fix. Cancelling the picker leaves the radio unchanged.

The previous Android and CachyOS implementations also enforced a fixed limit of 32 files in several places. A selection of 100 exceeded that limit. The current default is 256. Open **Share → Settings → Files per transfer** on Android or **Sharing → Files → Files per transfer** on the PC. Choose a value from 1 to 2,048 on each device. The smaller limit applies. At this checkpoint the combined byte limit was 64 GiB. The [subsequent audit](sharing-return-and-size.md) covers the global 1 TiB limit. Earlier releases remain limited to 32. A third-party picker may have its own selection or Android IPC limit.

## What changed for large selections

Both Android entry points accept multi-file share intents. The receiving engine validates the count and total size before creating destination files. Bluetooth offers that exceed one encrypted record are split into bounded authenticated records. Direct and internet-handoff connections accommodate the longer file list and resume offsets. Android can reopen staged selections with four-digit indexes, and the selection and result screens render visible rows as needed.

The desktop advertises its saved limit to an authenticated phone and enforces the limit in both the daemon and the transfer worker. The phone reuses the authenticated desktop Wi-Fi group even when call sharing is disabled.

## Desktop radio findings

On this CachyOS installation the driver sometimes retained a down `P2P-GO` interface after a group ended. One retained the PhoneBridge address even though there was no station or active access point. The daemon now requires an administratively up interface before binding its listener. The optional privileged helper releases its own address on exit, including when its DHCP child has dropped privileges. It preserves other groups and addresses.

The system journal also showed NetworkManager immediately closing a private group created directly through the supplicant. On a managed P2P adapter, the updated desktop lets NetworkManager initiate the saved connection. A phone waiting for a saved desktop can send a short-lived, keyed Bluetooth readiness signal. Choosing **Receive files** suppresses new desktop negotiations while the phone waits for another handset. The physical Wi-Fi interface and Ethernet keep their existing routes.

The S26 also invited the PC to resume a phone-owned group that the PC did not recognize. Android can search previously saved groups during [Wi-Fi Direct negotiation](https://android.googlesource.com/platform/packages/modules/Wifi/+/refs/heads/master/service/java/com/android/server/wifi/p2p/WifiP2pServiceImpl.java). After a fresh Samsung Wi-Fi Direct selection, the PC eventually became group owner. The PC now lets an old group finish disconnecting before retrying the same saved profile once. A cold reconnect without that manual selection was not verified on this pair. No saved Android networks were removed.

## Reproducible checks

Run these checks from the `phonebridge` directory with the matching debug apps and instrumentation installed on the paired devices.

```sh
python3 -B tools/verify_file_batch.py --count 1001 --transport direct
python3 -B tools/verify_file_batch.py --count 1001 --transport bluetooth
python3 -B tools/verify_desktop_batch.py --count 1001
python3 -B backend/tests/direct_status.py
ctest --test-dir backend/build --output-on-failure --parallel 3
```

The live batch checks use uniquely named generated files. USB carries test commands. Each receiver reopens the saved files and compares their contents. The checks restore the file limit and leave the user's verification settings alone. The Android-to-Android fixture opens the S26 receive screen and sends through the standalone S24 FE Share launcher.

| Witnessed check | Result |
|---|---|
| S24 FE → S26 Ultra, Wi-Fi Direct, 100 files | All 100 matched. The S24 FE owned the 5,200 MHz group. Aggregate SHA-256 `fb4805a98652f7f0c97d131f8c5ed51aad0ed82e98a15c2a513b7bca7c8b6034`. |
| S24 FE → S26 Ultra, Wi-Fi Direct, 1,001 files | All 1,001 matched, 48,940 bytes total. The S24 FE owned the 5,765 MHz group and the S26 was the client. Aggregate SHA-256 `74b25971dddc1886323ba167a0647b6610b68211db024f546f0bc989613a5210`. |
| S24 FE → S26 Ultra, Bluetooth, 1,001 files | All 1,001 matched, 48,940 bytes total. Both phones reported the same aggregate SHA-256, `ff9587d0469b7726002ce687675436902f2014b4715a6d822885789e3a64c073`. |
| Initial physical desktop baseline | One generated 180,245-byte file passed in both directions across a desktop-owned Wi-Fi Direct group. This was before the updates. |
| Updated CachyOS ↔ S26 Ultra, Wi-Fi Direct | 1,001 files and 45,937 bytes **in each direction**. Linux reopened every returned file. The aggregate SHA-256 on both ends was `0a4e6ac529f16124c59a4d1ce08c93ce95eb8961e4a2c6886502bb16f5f3803b`. Both transfers used the same desktop-owned group on channel 11. The pinned listener was bound to its P2P interface. The normal default route remained Ethernet. |
| S26 settings screen | 2,049 was rejected. Setting 1,500 persisted and the test restored the original limit. |
| CachyOS widget and worker | The Qt control rejected invalid counts and sent valid settings to the daemon. The worker saved and reopened 1,001 synthetic files and skipped all 1,001 on retry. |

All 13 desktop regression tests passed. The Android debug builds, unit tests and lint passed. Five additional checks on the physical S26 passed, covering TLS pinning, the Android Keystore key, interrupted transfers, duplicate filenames and the file-limit setting.

These are count and integrity tests using small files. The [separate large-file test](../phonebridge/RELIABLE-FILES-TESTS.md) covers a 10 GB payload.
