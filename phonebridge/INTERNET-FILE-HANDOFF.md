# Continue a nearby transfer over the internet

PhoneBridge Share 1.4 and Companion 1.5 can finish a file transfer after the devices move out of Wi-Fi Direct range. The Linux desktop supports sending and receiving. Update both ends. Earlier versions can still transfer nearby.

## How to use it

1. Start a Wi-Fi Direct file transfer as usual. While the devices are together, they exchange a one-transfer invitation over their authenticated, encrypted connection. It contains the connection candidates, ports and public certificate fingerprints needed to contact each other later.
2. If the nearby connection drops, look for the file connection notification. PhoneBridge tries to resume at the receiver’s saved position. Both devices must still be running the transfer and have an internet connection.
3. On a phone using cellular, or on another metered connection, choose **Continue this time**, **Always continue**, or **Abort**. Both devices apply their own preferences. The default is to ask. Choosing **Continue this time** applies to this transfer only. Aborting keeps the unfinished file for a later retry.

On Android, open **Share → Sharing settings → When devices move apart**. On the PC, open the **Phone companion → Sharing → Files** panel and scroll to **When devices move apart**. Internet continuation starts on. Turn it off to keep transfers nearby, or choose **Never use mobile data** on Android or **Never** on Linux. An unattended metered prompt times out without sending file contents.

## Which connection carries what

- A new phone-hosted group tries 6 GHz when both ends advertise support for the required radio and security mode. It then tries 5 GHz when supported and finally lets the system choose. A Linux PC joining a dedicated file group checks its radio and supplicant for 6 GHz and WPA3-SAE. A file transfer on the existing PC call group keeps that group's channel.
- Android can request a [Wi-Fi Direct operating band](https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pConfig.Builder#setGroupOperatingBand(int)). The radio, driver and local rules determine channel width. The app allows 160 or 320 MHz when the system negotiates it. It cannot force either width.
- Internet file data uses a direct, encrypted WebRTC data channel. Public STUN services help the peers discover addresses. They see network metadata. PhoneBridge supplies no TURN relay, cloud file storage or public file URL. Small connection checks may use mobile data while the nearby transfer is running. File contents wait for approval on both ends when approval is required.
- The online connection uses the original file list and fresh receiver offsets. The receiver verifies SHA-256 before publishing the finished files. Carrier NAT, firewalls, VPN routing or a lack of a usable internet route during setup can prevent a direct connection. In that case the partial file stays available for retry. The feature does not move a SIM call, call audio, clipboard or location session onto the file connection. Bluetooth-only file transfers retain their existing behavior.

## Verification on December 2, 2026

| Check | Result |
| --- | --- |
| S24 FE → S26 Ultra across different networks | A 65,536-byte generated file started on a real Wi-Fi Direct group at 5,765 MHz. The S26 received 32,768 bytes locally. After its WLAN was turned off and **Continue this time** was chosen, WebRTC selected cellular on the S26 and ordinary Wi-Fi on the S24 FE. The remaining 32,768 file bytes arrived. Both SHA-256 values matched. Small signaling and protocol overhead are additional. |
| Linux → S26 and S26 → Linux | Both physical-device transfers resumed at byte 32,768 over unmetered WLAN and verified the complete 65,536-byte files. The saved PC call group was offline. These checks forwarded only the first pinned TLS connection over USB and exercised the production internet transport over the actual network. |
| Desktop credit flow and consent | Real local DTLS/SCTP transfers in both directions resumed and verified a 640,000-byte fixture. Consent tests checked asking, continuing once, always continuing and blocking. These checks used no mobile data. |
| Wide channels | The preference order was tested in software. This run did not verify a 6 GHz, 160 MHz or 320 MHz physical link. No large transfer was repeated. |

## Reproduce the small checks

With the debug and test apps installed on the USB-connected Galaxies, run the following from the PhoneBridge source directory. The cellular test needs a person at the S26 to switch Wi-Fi off after the receiver reports ready, choose **Continue this time**, and turn Wi-Fi back on after completion. The test stops unless both phones start on unmetered WLAN and the mobile preference is set to ask.

```sh
python3 -B tools/verify_mobile_file_handoff.py --cellular
python3 -B tools/verify_desktop_handoff.py --phone s26
python3 -B backend/tests/internet_files.py -v
```

On Linux, install the `libdatachannel` runtime for internet continuation and `zenity` for the metered-data prompt. The normal Wi-Fi Direct path remains available without the internet transport.
