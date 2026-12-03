# Sharing in the desktop Phone companion

Open **PhoneBridge** from the applications menu or open the phone popup in the bar. Select **Sharing**, directly below **Settings**. A transfer also displays progress while the companion window is closed. The connection badge names the phone that will receive a file or clipboard text.

Under **Files → Files per transfer**, choose how many files the PC will send or accept in one batch. The default is 256. Enter a whole number from 1 to 2,048 and choose **Save limit**. Set the phone’s **Share → Settings → Files per transfer** to a compatible value. Both devices have a 1 TiB total size limit.

| Tab | What it controls |
| --- | --- |
| **Files** | Choose files to send over Wi-Fi Direct. During a transfer this tab shows progress and the measured speed in bits per second. You can cancel an outgoing transfer until the phone starts confirming delivery. **Open folder** opens the PC’s received files even when the phone is offline. |
| **Clipboard** | Allow or revoke access for the connected phone. To start two-way sync, also approve it in **Share → Clipboard** on the phone. **Send PC clipboard now** is available during that session. Opening the desktop page does not read or send your clipboard. |
| **Devices** | Turn Bluetooth discovery for saved phones on or off, connect a nearby saved phone over Wi-Fi Direct, or change the sharing name shown for this PC. Live location and NFC contact exchange are available in the phone apps. |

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
