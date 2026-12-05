# PhoneBridge

Use a Galaxy’s SIM from your Linux desktop. PhoneBridge Phone handles the call on Android and Companion connects it to the PC. The standalone app shows calls, phone alerts and file transfers through your desktop’s notification service. The optional Quickshell interface presents calls and transfers in its bar. Bluetooth hands-free carries the call audio. Call controls and contacts use authenticated Wi-Fi Direct. Nearby file transfers can continue over a direct internet connection when the devices move apart.

**PhoneBridge Webcam** is a standalone Android and Linux app that turns a phone into a wireless camera and microphone over Wi-Fi Direct. [Setup and supported formats](phonebridge/WEBCAM.md)

Use **Remote control** to share a phone screen from Companion and open it in its own Linux window. [Remote control setup](phonebridge/README.md#remote-phone-control)

## What to install

**PhoneBridge 2.0.0 beta preview** adds a multi-phone control center, encrypted clipboard sync, versioned backups and transfer diagnostics. To upgrade from 1.9.0, update the desktop package and each PhoneBridge Android app you use. [GitHub release](https://github.com/ygyciyciytciyc/PhoneBridge/releases/tag/v2.0.0-beta-preview) · [Release notes and SHA-256 checksums](docs/releases/2.0.0-beta-preview.md#sha-256-checksums)

| File in Releases | Where it goes | What it does |
| --- | --- | --- |
| [Linux desktop archive](https://github.com/ygyciyciytciyc/PhoneBridge/releases/download/v2.0.0-beta-preview/PhoneBridge-Desktop-linux-x86_64.tar.gz) | CachyOS or Arch Linux, x86-64 | Standalone Qt companion, optional Quickshell bar, daemon and tools for webcam, remote control and backups. |
| [Phone APK](https://github.com/ygyciyciytciyc/PhoneBridge/releases/download/v2.0.0-beta-preview/PhoneBridge-Phone.apk) | Android handset with the SIM | Default dialer, call journal, SMS drafts, offline screening and programmable in-call keypad tones. |
| [Companion APK](https://github.com/ygyciyciytciyc/PhoneBridge/releases/download/v2.0.0-beta-preview/PhoneBridge-Companion.apk) | Same handset | Desktop pairing, call controls, contacts, screen sharing and file transfers. |
| [Share APK](https://github.com/ygyciyciytciyc/PhoneBridge/releases/download/v2.0.0-beta-preview/PhoneBridge-Share.apk) | Any participating Android phone | Files, location, contact cards and clipboard. On a phone with Companion installed, both UIs use the same sharing service. |
| [Webcam APK](https://github.com/ygyciyciytciyc/PhoneBridge/releases/download/v2.0.0-beta-preview/PhoneBridge-Webcam.apk) | Android phone used as a camera or microphone | Sends camera video and microphone audio over Wi-Fi Direct to the Linux webcam receiver. |

All four apps require Android 15 (API 35) or newer. A file-sharing-only phone can install Share by itself. Webcam also works on its own. For desktop SIM calls, install Phone and Companion on the handset that has the SIM.

## Set it up

1. **Install the Android apps.** Open the APKs on the handset and approve installation for the app you used to open them. With USB debugging enabled and one phone connected, you can also run these commands from your download folder.

   ```sh
   adb install -r PhoneBridge-Phone.apk
   adb install -r PhoneBridge-Companion.apk
   adb install -r PhoneBridge-Share.apk
   ```

   Select **PhoneBridge Phone** under **Settings → Apps → Choose default apps → Phone app**. In Phone, open **Keypad → ⋮ → Dialer appearance** to change the keypad, number field or background. Open **Settings → Call appearance → Call screen style** to preview and customize incoming and active calls.

   Open **Settings → DTMF profiles** in Phone to save menu choices, voicemail steps or conference codes. Run a profile from the keypad during a connected call. [DTMF profile instructions](phonebridge-phone/README.md#programmable-dtmf-profiles)

2. **Choose a desktop interface.** The standalone app needs the common runtime packages plus `pyside6 libnotify`. Run the full installer from your graphical session for a first install or a 2.0.0 upgrade. It updates the daemon and preserves saved pairing. [Desktop dependencies and installation](packaging/desktop/README.md#install-on-cachyos-or-arch-linux)

   ```sh
   tar -xzf PhoneBridge-Desktop-linux-x86_64.tar.gz
   python3 PhoneBridge-Desktop/install.py --frontend standalone
   systemctl --user daemon-reload
   systemctl --user import-environment DISPLAY WAYLAND_DISPLAY XDG_CURRENT_DESKTOP
   systemctl --user enable --now phonebridge.service phonebridge-desktop.service
   "$HOME/.local/bin/phonebridge-desktop"
   ```

   On an upgrade, restart `phonebridge.service` and the service for your selected interface between calls. Open **PhoneBridge** from the applications menu. Closing the window keeps live alerts active. Select a call notification to open its controls or a transfer to open Sharing. Use **PhoneBridge → Quit PhoneBridge** to exit. For the Quickshell bar, install with `--frontend bar` and start `phonebridge-bar.service`. Calls and transfer progress appear under the clock. Choose one PhoneBridge interface for login so each event appears once. [Switching desktop interfaces](packaging/desktop/README.md)

3. **Pair over Wi-Fi Direct.** On the phone, open **Companion → Direct Wi-Fi → Find nearby desktops**. Open PhoneBridge or the battery/phone button on the bar, choose **Pair phone → Wi-Fi Direct** and select the handset. Select the PC on the phone and accept the connection. In the desktop panel choose **Pairing code**, then scan or paste that invitation on the phone.

4. **Turn on calls and contacts.** Enable **Desktop Mode** and **Settings → Calls → Cellular calls** in Companion. On the PC run `~/.local/bin/companionctl calls.arm '{"enabled":true}'`. For contacts, enable **Settings → Data sync → Contacts** on the phone and tap **Sync enabled data now**.

5. **Connect PC audio.** Pair the phone with the PC in Android’s Bluetooth settings, enable **Calls** for the PC, then pick the handset under **Call audio** in the desktop companion. Ring the SIM from another phone. Answer on the desktop and check both the PC microphone and playback device. The desktop guide includes device selection for a USB mic and Bluetooth earbuds.

## Open sharing on the PC

Manage incoming-call screening in **PhoneBridge Phone → Settings → Caller ID and blocking** or on the paired desktop in **Settings → Spam protection**. The phone checks community lists, personal rules, contact allowlists and repeat calls offline. [Spam protection settings and import formats](phonebridge-phone/README.md#offline-spam-protection)

Open **PhoneBridge → Sharing** in the standalone app, run `phonebridge-desktop --sharing`, or select **Sharing** in the bar’s phone panel. Both interfaces report live transfer progress, speed, route and the final result while the sharing page is closed.

**Settings → File transfer engine** lets you switch between **Classic** (the default) and **Enhanced**. Select the same engine under **Share → Settings** on each phone. Enhanced streams selected documents, sends up to four files concurrently and supports desktop drag and drop, local Wi-Fi or Ethernet, USB cable, USB tethering, phone-to-phone delivery through the desktop and continuous folder sync. [Enhanced setup and transfer steps](phonebridge/FILE-SHARING.md#enhanced-file-transfers)

| Tab | What you can do |
| --- | --- |
| **Files** | Choose files for the connected phone, see progress and speed in bits per second, cancel an outgoing transfer, or open the received files folder. |
| **Clipboard** | Allow or revoke access for the connected phone. Once an approved two-way session is active, you can send the PC clipboard immediately. |
| **Devices** | Find nearby saved phones using Bluetooth, connect over Wi-Fi Direct, or change the PC’s sharing name. |

The header shows whether the phone is connected. You can open received files and manage discovery while the phone is offline. Live location and NFC contact cards remain phone-to-phone features. The [desktop sharing guide](docs/desktop-sharing.md) describes the panel and its verification.

## Share a file

Open **PhoneBridge Share → Send files**, choose your files and select the receiver. For a first phone-to-phone transfer, open **Receive files** on the other phone and touch their backs together. Choose **Always** at the trust prompt if you want to save that phone. After that, each phone can choose **Find saved devices with Bluetooth** in Sharing settings, including background availability. On the PC, open **Phone companion → Sharing → Devices** and turn on discovery under **Saved phones nearby**. A paired phone and PC exchange their discovery key over Wi-Fi Direct.

Bluetooth finds nearby saved devices. By default file data travels over Wi-Fi Direct. The progress screen reports transfer speed in bits per second. Transfers to a connected PC reuse its existing group so the desktop call connection can stay up. Completed files appear in the receiver’s folder for that file type. [Sharing modes and approvals](phonebridge/FILE-SHARING.md)

**Large selections.** Companion, Share and the matching desktop package allow **256 files per transfer** by default. On Android, open **Share → Settings → Files per transfer**. On CachyOS, open **Sharing → Files → Files per transfer**. Enter a number from **1 to 2,048** on each participating device. For 1,001 files, both ends must allow at least 1,001. The combined size limit is **1 TiB** for both phone-to-phone and desktop transfers. The [1.5 preview](docs/releases/initial-preview.md) accepts up to 32 files.

### When a transfer moves out of range

Keep **Continue files over the internet** enabled on both devices. A transfer starts nearby and resumes over an encrypted peer-to-peer connection if Wi-Fi Direct drops. Each device asks before using metered data unless you have saved a choice. On Linux, install `libdatachannel` and open **Phone companion → Sharing → Files** to change the setting. The [handoff guide](phonebridge/INTERNET-FILE-HANDOFF.md) covers the 6 GHz preference, limits and short cellular test.

### Resume a transfer or pair without NFC

If a transfer stops, open **Share → Transfers**, select it, choose **Resume transfer** and pick the same receiver. If the file picker opens, choose the original file. Both devices verify the final SHA-256. **Skip identical files already received** is on by default.

On Android, photos go to **DCIM**, office and text files to **Documents**, videos to **Movies**, and audio to **Music**. Unknown extensions go to **Downloads**. Unfinished transfers stay under **Downloads/PhoneBridge**. Open **Share → Settings → Receiving folders** to change a rule or grant access to another folder. Desktop users can set extension rules in a [local configuration file](phonebridge/FILE-SHARING.md#resume-duplicates-and-receiving-folders).

To save a phone without an NFC tap, open **Devices → Pair a phone with QR** on both phones. Show an invitation, scan the reply, confirm the device name and scan the final confirmation. No file is sent by pairing.

### Receive on a saved phone without opening Share

Update both phones. On the receiving phone, open **Share → Settings → Background receiving**, enable **Receive from saved phones**, and allow Nearby devices and notifications. It starts off. A saved phone can now send while you use other apps. The live notification shows progress and speed, offers **Cancel**, and confirms when the file has been saved to its receiving folder.

Turn on **Verify each background transfer** if you want to tap a notification and use the system biometric sheet before any file is accepted. Your global receive-verification setting also applies. See the [background transfer guide](docs/background-phone-transfers.md) for the device checks.

On a previously paired S26 and a compatible CachyOS adapter, the [phone-owned connection](phonebridge/DIRECT-WIFI.md#phone-owned-group-on-cachyos) can carry files, contacts, notifications and call signaling while the PC stays on regular Wi-Fi. Cellular voice continues to use Bluetooth.

To keep your Wi-Fi connection while transferring, choose **Phone-to-phone transport → Bluetooth for background transfers**. Choose **Bluetooth for all phone transfers** if you also want it while Share is open. Either phone can request Bluetooth. It is slower, needs no router, and leaves each phone’s Wi-Fi connection alone. PC transfers start on Wi-Fi Direct and can continue over the internet when both ends allow it.

## Location, contact cards and clipboard

Open **PhoneBridge Share**, or open **Share** in Companion. Both entry points use the same settings on a phone with both apps installed. Each feature starts off. **Require biometrics** can be enabled separately on each feature. Global send and receive verification still applies. You can always stop a live location session immediately.

### Share your location

1. On both phones, open **Location** and turn on **Enable live location**. Only the sender needs Android location permission. Approximate location also works.
2. On the sending phone enter a duration from 1 minute to 24 hours, then choose **Share live location**. Tap the phones together with the recipient on the Location screen, or select a nearby saved phone. The recipient must accept.
3. When the phones are already apart, select a saved phone and choose **Invite over the Internet**. Forward the encrypted invitation in a messaging app. The recipient opens it in PhoneBridge, accepts and sends back the **connection reply**. Open the reply in PhoneBridge. If a messenger does not recognize the link, share the full text to PhoneBridge through Android’s share sheet.
4. The recipient sees the latest position, accuracy and remaining time, and can open the point in a maps app. Choose **Stop sharing now** in Share or **Stop** in the ongoing notification. Turning the feature off also stops it.

A nearby tap or Wi-Fi Direct connection exchanges connection details. Positions then travel directly over an encrypted WebRTC data channel on regular Wi-Fi or mobile data. Google and [Cloudflare STUN](https://developers.cloudflare.com/realtime/turn/) help discover network addresses. They see the connection request and do not receive the coordinates. There is no location server or TURN relay. Some carrier NATs, firewalls and network changes prevent a direct connection. If it drops, the recipient’s current position clears and an expired or stopped session cannot resume. Coordinates are kept only in memory. A recipient can still save a point they have already seen.

**Send a place from Google Maps.** Open a place, choose **Share → PhoneBridge Share**, then **Choose pin recipient**. Tap a phone or select a nearby saved one. For a saved phone on a different network, choose **Send pin over the Internet** and exchange the private invitation and reply. Only connection details are in the invitation. The pin itself is sent once over the direct connection, without requesting either phone’s location. The recipient can open or clear it in **Location**.

### Exchange contact cards

On each phone, enable **Contact card**, fill in just the fields you want to share, and choose **Save my card**. Both people choose **Ready to exchange cards** and touch their unlocked phones together. Both receive the other card. **Save to contacts** opens the Android contact editor for review. **Clear received card** removes the received copy from Share.

### Share and manage clipboard items

In **Share → Clipboard**, enable sharing and choose **Send latest clipboard** or **Start two-way auto-sync**. Select one saved recipient. On the PC, allow the connected handset under **Sharing → Clipboard**. For phone-to-phone sync, open Share on both phones and accept the session. Transfers use the paired, encrypted Wi-Fi Direct connection.

Enable **Background sync** on the phone to receive copies while another app is open. To send copies made in other apps automatically, choose **Enable keyboard**, then **Choose keyboard** and select **PhoneBridge keyboard** in Android. The keyboard offers a globe button to switch back. Sessions that require biometric verification use Share in the foreground. **Device permissions** controls eligible recipients. **Turn off auto-sync** ends the session and clears the saved PC selection.

Clipboard entries can contain plain text (24 KiB), HTML with a plain-text fallback (96 KiB of markup), PNG, JPEG, GIF or WebP images, or up to eight file references totalling 2 MiB. Recipients can paste files through local Android content URIs or Wayland file URLs. Both ends skip copies flagged as sensitive by the source.

Open **Clipboard history** on Android or **PC clipboard history** on the desktop to search text or filenames, copy an entry again, pin it, set its expiration or delete it. Each device keeps its own history. New entries expire after one day by default. Pinning protects against capacity eviction. The selected expiration still applies to pinned entries. PhoneBridge clears an expired system clipboard item when it still owns the item and the platform grants access. Each history holds up to 80 entries and 32 MiB of encoded content.

## Multi-phone desktop control center

Open **Devices** in the desktop phone companion to see paired handsets, battery and charging state, Wi-Fi Direct connectivity and the last time an offline phone was seen. **Pair phone** displays a private invitation. With the PC hosting a group, a compatible second handset can scan the code and join the running group. A phone-hosted group serves its selected desktop connection.

Select a handset to open its contacts, call history, sharing controls and call audio. Other connected phones keep reporting status and permitted notifications. Each handset has independent **Notifications** and **PC call audio** switches. **Disconnect** pauses that device, **Reconnect** permits it to reconnect, and **Forget** removes its desktop trust. The standalone Share client reports battery and connection state. Cellular calling uses Companion with desktop calling enabled.

When dialing, choose the phone and an active SIM, or leave **Phone default** selected. The desktop rechecks the chosen handset and SIM before dispatch. Shared desktop call audio uses the selected handset and its bound hands-free endpoint.

## Source map

| Folder | Contents |
| --- | --- |
| [phonebridge-phone](phonebridge-phone/) | Complete Android dialer project, Gradle wrapper, resources and tests. |
| [phonebridge](phonebridge/) | Gradle project for [Companion](phonebridge/app/), [Share](phonebridge/share/), their [shared library](phonebridge/sharing/) and [Webcam](phonebridge/webcam/). |
| [phonebridge/backend](phonebridge/backend/) | Current C++ desktop daemon and CLI, radio and audio helpers, and tests. The earlier Python desktop implementation is also included in [phonebridge/desktop](phonebridge/desktop/). |
| [desktop](desktop/) | Standalone Qt companion, application launcher runtime and native desktop notifications. |
| [quickshell](quickshell/) | The custom shell, complete status bar, call cards, preview picker, QML, scripts, artwork and sounds. The bar starts from [shell.qml](quickshell/shell.qml). |
| [packaging](packaging/) | Desktop packaging and installation, launcher, systemd units and release preparation. See the [publishing guide](RELEASING.md). |
| [source-history](source-history/) | Original call-card bindings as a reverse patch and the bar’s historical maintenance scripts. |

## Build from source

**Android.** Install JDK 17, Android SDK Platforms 37.0 and 37.1, Build Tools 37.0.0 and NDK 28.2.13676358. Set `ANDROID_HOME` to the SDK location, or set `sdk.dir` in a local `local.properties` in each project. From the repository root run the following in a POSIX shell. Gradle can download its pinned distribution and dependencies on the first run.

```sh
(cd phonebridge-phone && ./gradlew :app:assembleRelease)
(cd phonebridge && ./gradlew :app:assembleRelease :share:assembleRelease :webcam:assembleRelease)
```

Find the unsigned files in each module’s `build/outputs/apk/release/` directory. Sign the APKs with the SDK’s `apksigner`. Phone, Companion and Share use the same Android key. Phone and Companion use signature-protected permissions, and co-installed Share delegates to the matching Companion. For local development, replace `assembleRelease` with `assembleDebug` in the Android tasks and build using the same user account.

**Desktop.** Install the runtime packages in the desktop guide plus `base-devel cmake ninja pkgconf`. These commands build the daemon and CLI and package both desktop interfaces. To run the standalone app directly against a running daemon, use `python3 -B desktop/app.py`.

```sh
cmake -S phonebridge/backend -B build/native -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/native
python3 packaging/build-desktop.py build/native build/PhoneBridge-Desktop-linux-x86_64.tar.gz
```

For the integration tests, the project pins its WebSocket and D-Bus fixture dependencies. With the system `python-cryptography` package installed, run these commands from the repository root.

```sh
python3 -m venv --system-site-packages build/test-python
build/test-python/bin/python -m pip install -r phonebridge/desktop/requirements.txt
cmake -S phonebridge/backend -B build/native -DCOMPANION_TEST_PYTHON="$PWD/build/test-python/bin/python"
ctest --test-dir build/native --output-on-failure
python3 -B packaging/tests/desktop_ui.py
```

## Android signing

The four 2.0.0 beta preview APKs are non-debuggable release builds signed with the same **development certificate** as earlier previews. Its SHA-256 fingerprint is `c9b6d4c8f9de816c5446a1174a0564c7ed4ef7bed239c14d02f23a3b7fe086d7`. Install each APK over the corresponding earlier preview to preserve app data and pairing.

## Desktop build and verification

The [two-phone clipboard test](phonebridge/tools/verify_phone_clipboard.py) checks the Android system clipboard on two USB-connected, mutually saved Galaxies. It sends text, HTML, PNG and two-file selections over Wi-Fi Direct in both directions. The [control center test](phonebridge/tools/verify_device_center.py) temporarily joins the S24 FE to the S26’s desktop-hosted group, checks both phones and their policies, validates the S26’s active SIMs and removes the temporary pairing.

On Hyprland, a Galaxy S26 Ultra exchanged four generated files with the PC in each direction. During a separate 16 MiB send, one SwayNotificationCenter notification updated through completion and the phone verified the file’s SHA-256. GNOME and KDE Plasma coverage used isolated notification-service tests for live updates and actions. [Desktop test report](docs/desktop-sharing.md#standalone-and-quickshell-verification)

The exported bar uses bundled helper paths and a configurable weather location. Its ringing and in-call layouts match the installed bar. The packaged QML selects controls from the current call session when switching between previews and a carrier call. [Original call-card bindings](source-history/quickshell-original-call-bindings.patch)

The [personal sharing report](docs/personal-sharing-verification.md) covers the earlier phone and desktop checks. See the [transfer tests](phonebridge/RELIABLE-FILES-TESTS.md) and [internet handoff tests](phonebridge/INTERNET-FILE-HANDOFF.md#verification-on-december-2-2026) for the later builds. On an isolated Wayland desktop, the installed bar acknowledged an incoming test call. Clicking **Answer** and **End call** on its rendered cards delivered both commands to the simulated handset over the authenticated connection.

To check a download, compare its `sha256sum` with the value in that version’s release notes. Maintainers can use the publishing guide to prepare all five downloads. [Publishing guide](RELEASING.md)

Companion and Share include [WebRTC](phonebridge/third-party/webrtc/README.md) for internet transfers and [ZXing](phonebridge/third-party/zxing/README.md) for QR pairing. Their notices are included in the repository.

### Versioned device backups

Open **Devices → Backups** on the desktop. Choose a phone, a local repository directory and a passphrase. Keep the passphrase somewhere you can recover it. The desktop uses restic repository format 2 with authenticated encryption, content-addressed blocks and Zstandard compression. Install the `restic` package on the desktop. [Restic repository format](https://restic.readthedocs.io/en/stable/100_references.html)

On the phone, open **Share → Desktop folder** and select the Android folder the paired desktop may read. The desktop can snapshot that entire tree or several subfolders. **Back up PhoneBridge records** grants that desktop access to the record collections. Use **Load record collections** to choose the contact card, transfer policy, pinned clipboard entries, and, when PhoneBridge Phone is installed, the call journal, personal screening rules, speed dial and SMS drafts.

Each completed snapshot has a timestamp and a device identity. Files are re-read because some Android document providers report coarse modification times. Unchanged blocks reuse existing encrypted content. Set recent, daily, weekly and monthly counts in **Retention**. PhoneBridge applies the policy after a successful backup and retains at least one snapshot for that phone.

On **Snapshots**, open the repository and select the version and items to restore. You can save them to the PC while the phone is offline. For restoration to the phone, share the original folder with editing enabled or turn on **Allow record restoration**. Restoring a record collection replaces that collection. Other files and collections keep their current contents.
