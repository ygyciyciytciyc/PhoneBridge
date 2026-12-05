# Sharing in the desktop Phone companion

Open **PhoneBridge** from the applications menu or open the phone popup in the bar. Select **Sharing**, directly below **Settings**. A transfer also displays progress while the companion window is closed. The connection badge names the phone that will receive a file or clipboard item.

Under **Files → Files per transfer**, choose how many files the PC will send or accept in one batch. The default is 256. Enter a whole number from 1 to 2,048 and choose **Save limit**. Set the phone’s **Share → Settings → Files per transfer** to a compatible value. Both devices have a 1 TiB total size limit.

The **File transfer engine** setting is available from desktop **Settings** and the **Files** tab. **Classic** is selected by default. Choose **Enhanced** on the PC and in Android’s Sharing settings to send over the local network or a USB cable. The Files tab shows the PC’s interface addresses, lets you select a paired phone, and accepts files dropped from your file manager. [Android setup, desktop relay and folder sync](../phonebridge/FILE-SHARING.md#enhanced-file-transfers)

| Tab | What it controls |
| --- | --- |
| **Files** | Choose files to send over Wi-Fi Direct. During a transfer this tab shows progress and the measured speed in bits per second. You can cancel an outgoing transfer until the phone starts confirming delivery. **Open folder** opens the PC’s received files even when the phone is offline. |
| **Clipboard** | Allow or revoke access for the connected phone. To start two-way sync, also approve it in **Share → Clipboard** on the phone. **Send PC clipboard now** sends the current item during an active session. Search text and filenames in **PC clipboard history**, pin entries, adjust expiry or use **Save current copy**. The panel reads the system clipboard when you request a copy or start sharing. |
| **Devices** | Turn Bluetooth discovery for saved phones on or off, connect a nearby saved phone over Wi-Fi Direct, or change the sharing name shown for this PC. Live location and NFC contact exchange are available in the phone apps. |

## Enhanced hardware verification, December 4, 2026

The Galaxy S26 Ultra and S24 FE connected to the router over Wi-Fi. The Linux desktop used Ethernet. Five generated documents made it from the S26 to the desktop, from the desktop to the S24, and from the S26 to the S24 through the desktop. Each transfer checked the bytes at the receiver. The app used a disposable desktop pairing in those checks. The S26 reported 802.11n at 2,462 MHz on this run.

The S24 also sent and received the five files via Android Open Accessory, then again via Android USB tethering. For tethering, the receiver verified that every connection came from the phone's USB interface address. The batch digest, calculated over the five binary SHA-256 values in file order, was `adfab1512dfec6665c257b3c203dd72e22b14d2750b350aae29038e56901366b`. The real Android folder-sync service copied a nested document over the accessory connection and picked up its second version on a subsequent scan.

The installed desktop daemon and the S26's existing pairing also completed a round trip through Android's share intent, receiver picker and **Accept files** button. Both copies had SHA-256 `4d29f58f7fd603bb5743014c171aa259f714de5d9fb968c00ec9d809e6e4a72e`. The standalone Qt window accepted a multi-file drop, including filenames with a space and a number sign, and addressed it to the selected phone. All 16 native tests passed.

The Classic engine found the previously saved phones over Bluetooth and sent three generated files using the S24 FE as Wi-Fi Direct group owner and the S26 Ultra as client. The two batch hashes matched. A separate physical NFC tap between the S26 and S24 completed on both screens. Classic recognized an identical 443,213-byte fixture on the receiver, and its SHA-256 matched the source when read back independently. The desktop widget reconnected after installation. The separate Classic desktop Wi-Fi Direct status probe could not establish a phone group because the workstation exposed no Wi-Fi interface during this check.

With the debug and test APKs installed, run `python3 -B phonebridge/tools/verify_enhanced_files.py --help` for the hardware fixture modes. The installed-desktop check sends a generated file through the normal UI, verifies it on both devices and restores the engine selection. Cable and tether modes require selecting the physical S24 FE before testing.

## Standalone and Quickshell verification

On December 3, 2026, the USB-connected Galaxy S26 Ultra hosted the paired Wi-Fi Direct group. Twelve generated files went from the PC to the phone and back. The two endpoints verified the same batch SHA-256 digest. The standalone app observed sending, sent, receiving and received. The installed Quickshell card was on screen during all four stages. The UI-only installation passed its 22-path restore check.

On a separate 16 MiB send, the installed standalone app reported 43%, 70%, 75% and 84% before completion, with a peak observed payload rate of 115.6 Mbit/s. The handset’s SHA-256 matched the source, and the test file was removed.

A private desktop session exercised a second launcher invocation, notification updates while the main window was closed, simultaneous incoming-call controls and file progress, and the final success, failure and cancellation states. The native suite passed all 15 tests.

With the desktop-native notifications installed, the S26 Ultra and PC exchanged four generated files in each direction and verified their contents. SwayNotificationCenter accepted sending, sent, receiving and received notifications. On a separate 16 MiB send, it updated one notification through 0%, 27%, 46%, 100% and completion. The phone verified the file’s SHA-256. The existing Quickshell transfer card appeared for both directions.

Standalone tests exercised simultaneous calls, video requests, reminders, mirrored phone alerts and transfers on private notification services with GNOME and KDE session identifiers. They also checked notification actions, desktop suppression, service restarts and the Qt fallback. The physical graphical-session check used Hyprland and SwayNotificationCenter.

## Earlier sharing-panel checks

- On the workstation, the existing Quickshell bar opened the new page. The widget reconnected to the native service. All 19 installed paths passed the rollback check.
- On a private Wayland display, pointer clicks selected **Sharing** directly below **Settings**. With an authenticated test phone, the rendered controls showed a live transfer rate, cancelled a transfer, switched discovery, and granted and revoked clipboard access. Test text went in both directions. The desktop’s real clipboard was left untouched.
- All nine native tests passed, including completed file delivery with a matching SHA-256 digest and cancellation before delivery. A separate rendered check exercised the incoming-call **Answer** button, the in-call **Hang up** button and call previews.
- The physical S26 was offline over Wi-Fi Direct when the desktop build was installed. This check did not verify a transfer with that handset or place a SIM call. The Android apps are unchanged.

For installation and the optional command that opens this page, see the [desktop guide](../packaging/desktop/README.md).
