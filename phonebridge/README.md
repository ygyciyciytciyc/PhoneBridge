# PhoneBridge

Companion 1.8.1 and Share 1.7.1 restart discovery when Android silently stops a Bluetooth scan, so saved devices can find each other again after time apart. A batch can total **1 TiB** across phones or between a phone and CachyOS. Each endpoint can set its own file-count limit. [Release notes](../docs/releases/1.8.1-preview.md) · [File sharing](FILE-SHARING.md) · [Device tests](../docs/sharing-return-and-size.md)

**PhoneBridge Share** is the standalone Android app for file transfers, location, contact cards and clipboard sharing. Both launchers use the same sharing engine when the matching Companion is present. The Share app also runs independently. [File sharing](FILE-SHARING.md)

Share can resume interrupted deliveries and skip files the receiver already has. Use **Devices → Pair a phone with QR** when an NFC tap is impractical. To choose where received files go, open **Settings → Receiving folders**.

Set **Share → Settings → Files per transfer** on both devices for a large batch. Companion 1.7, Share 1.6 and the updated CachyOS daemon default to 256 files and accept a limit up to 2,048. The desktop setting is under **Sharing → Files**. [File counts, size limits and older peers](FILE-SHARING.md#large-selections)

The [batch-transfer audit](../docs/sharing-batch-audit.md) records the hardware checks and the separate CachyOS reconnect findings.

PhoneBridge connects the Galaxy S26 Ultra to the phone widget in the CachyOS Quickshell bar. CachyOS hosts first-time Wi-Fi Direct pairing. A saved Galaxy can host later connections when its desktop profile uses the dedicated station. Companion binds its pinned TLS connection to the Galaxy’s group interface and checks the saved desktop identity. The Galaxy’s selected phone app and Android Telecom handle cellular calls and audio. [Direct Wi-Fi verification and rollback](DIRECT-WIFI.md)

Phone-to-phone transfers use the sender’s Wi-Fi Direct group. Transfers to the connected desktop reuse the authenticated control group. The S26 can host this group on a supported PC with the [dedicated station helper](DIRECT-WIFI.md#phone-owned-group-on-cachyos). The sending Galaxy serves the selected file and applies its per-direction biometric settings. [File sharing, settings and rollback](FILE-SHARING.md)

[Internet file handoff](INTERNET-FILE-HANDOFF.md) lets a nearby transfer resume directly between the original devices when Wi-Fi Direct disconnects. Both Android apps and the Linux desktop include a switch for this feature and separate metered-data consent. New file groups prefer a mutually supported 6 GHz band and fall back to 5 GHz.

Saved phones can also [deliver files in the background](FILE-SHARING.md#receive-while-share-is-closed). Receiving, the extra biometric check and the slower Bluetooth transport are individually opt-in. The Bluetooth route leaves each phone’s Wi-Fi in place and can be limited to background deliveries.

## Personal sharing

Standalone Share and the Share screen in Companion support timed peer-to-peer location, map pins from Android’s share sheet, reciprocal NFC contact cards and clipboard text with a saved phone or the paired PC. Each feature starts off and has its own biometric setting. Follow the [personal sharing guide](FILE-SHARING.md#location-contact-cards-and-clipboard) for permission choices, direct Internet invitations and clipboard behavior.

## Using the connection

Open the battery/phone widget and select **Connected** or **Pair phone**. In Companion choose **Direct Wi-Fi → Find nearby desktops** and select the PC. In the desktop widget choose **Wi-Fi Direct** and select the Galaxy. On a new phone use the desktop’s **Pairing code** to review and trust its identity in Companion. Previously paired devices reuse their keys. Companion displays the group frequency.

For desktop sharing, open the same popup and choose **Sharing** below **Settings**. **Files** sends files and opens the received folder, **Queue** schedules files for saved phones, **Clipboard** controls per-phone access, and **Devices** finds saved phones and lets you change the PC’s sharing name. [Sharing setup and controls](FILE-SHARING.md)

| Feature | Behavior on this connection |
| --- | --- |
| Cellular calls | With PhoneBridge Phone selected, Companion forwards its real Telecom state and available controls over the saved connection. Companion’s **Settings → Calls → Cellular calls** owns the opt-in. When desktop controls are enabled, a real incoming call uses the same ringing and active-call popups as the previews. A locked handset stays asleep while an awake, unlocked desktop confirms it is showing that call. The handset resumes its normal incoming alert if the desktop goes away. |
| SIM call audio | Pair the phone and PC in Bluetooth settings with **Calls** enabled. In the desktop connection panel, choose the paired Galaxy under **Call audio**. Android Telecom routes the conversation to the PC as a hands-free headset. The desktop continues to dial, answer, mute and end calls over Wi-Fi Direct. |
| Voicemail | The desktop can play ringtone previews, manage greetings and play saved messages. Desktop recording and automatic answering remain unavailable. |
| Data and notifications | Enable contact, history, ringtone or notification sync individually. With **Settings → Data sync → Contacts** enabled and Android contacts permission granted, the phone’s directory appears on the PC. Contacts retain their original and normalized numbers, including a display-only entry for contacts without a number. Observed history supplies a fallback when Android restricts its call log. Notification forwarding respects per-app selection, redaction and exposed actions. |
| Carrier video | An eligible SIM video call can share the remote party’s video with the desktop for that call. Desktop video calls request receive-only video. |
| Disconnect or revoke trust | Android **Settings → Connection** can disconnect or revoke a desktop. The desktop can also revoke the paired phone. |

The desktop retains the eight call previews, its dial pad and per-number preferences. Foreground service recovery, heartbeats, signed peer challenges and acknowledged messages run inside the installed application. The phone's local network permission controls access. USB ADB is used for development and physical verification.

## Transfer and connection diagnostics

Open **Transfers → Diagnostics** in Companion’s share screen or in PhoneBridge Share. With a paired desktop connected, the idle dashboard shows heartbeat latency and jitter alongside the control socket’s TCP measurements. It also shows Wi-Fi frequency, signal strength, battery temperature and Android thermal pressure. During a delivery, open **Diagnostics** from the transfer screen. The last 24 transfer records can retain their final readings.

The throughput plot samples newly transmitted payload every half second. The sustained rate divides payload bytes by elapsed time starting at the first data phase. It includes stalls, handoffs and receipt waits. Verified resume offsets and identical files add zero bytes. The socket counters cover retransmitted TCP segments on this phone, smoothed round-trip time and TCP round-trip variation. Internet handoffs use the selected WebRTC candidate pair for latency and changes between RTT samples. Bluetooth and USB accessory transfers show the measurements available for their transport.

Disk read, disk write and SHA-256 rates use the bytes and elapsed work time from local file or document-provider operations. The write rate includes the receiver’s file sync. The dashboard identifies retry reasons and estimates a bottleneck when the readings show thermal pressure, connection recovery, a weak radio link or a local processing limit. Android and driver availability vary by interface. A missing measurement appears as **Unavailable**. A reported zero retransmission count means the kernel measured zero.

The USB Galaxy S26 Ultra sent a generated 32 MiB file to the S24 FE over a 5,180 MHz Wi-Fi Direct group. Both endpoints stored the same SHA-256. The sender measured 313.2 Mbit/s sustained, a 25.8 ms TCP round-trip time, 7.2 ms of RTT variation, three retransmitted segments and zero transfer retries. Its battery sensor reported 32.0 °C. Neither handset exposed RSSI on that P2P interface. The reverse saved-device test verified 12 files, the physical NFC tap initiated a three-file transfer and the paired desktop exchanged eight files in each direction.

A separate 16 MiB transfer resumed from a verified 512 KiB offset after an interruption. Resending the completed file transferred zero payload bytes.

With the matching debug and instrumentation APKs installed, these commands exercise the same hardware paths from this directory.

```fish
python3 -B tools/verify_background_files.py --receiver s24 --wifi-direct --bytes 33554432
python3 -B tools/verify_file_batch.py --count 12 --transport direct
python3 -B tools/verify_file_batch.py --count 3 --transport nfc
python3 -B tools/verify_desktop_batch.py --count 8
python3 -B tools/verify_phone_resume.py
```

## Remote phone control

1. Connect Companion to its saved desktop over Wi-Fi Direct. On the phone, open **Remote control**. Turn on **Playback audio** or **Remote input** for this session if desired. Android asks for audio permission and offers a separate **PhoneBridge remote input** accessibility service.
2. Tap **Share screen** and approve Android’s full-screen capture prompt. On Linux, open **PhoneBridge Remote Control** from the application menu, **PhoneBridge → Remote control** in the desktop app, or **Remote control** in the bar’s phone connection panel.
3. Select the handset and choose **Open phone**. Repeat from another paired phone on the same direct group to open another window. Each window stays attached to its original session.

Click or tap to touch the screen. Drag to swipe, use the mouse wheel to scroll, or use multiple fingers on a desktop touchscreen. Type or paste into a focused Android text field. The toolbar provides **Back**, **Home** and **Recents**. Right-click and Escape also go back. Password fields, Android permission prompts and lock screens restrict remote input.

Companion sends H.264 over the paired, pinned TLS connection. The native viewer tries the installed hardware decoders and shows the active decoder in its status bar. Slow links discard old video and resume from a key frame. Playback audio uses stereo 48 kHz PCM from apps that permit Android playback capture. [Android playback capture](https://developer.android.com/media/platform/av-capture)

Closing the phone window, tapping **Stop sharing**, losing the direct connection, or turning off the handset display ends the session. Unlock the phone and approve a new share to reconnect. [Android screen-sharing lifecycle](https://developer.android.com/media/grow/media-projection)

For physical verification, install the Companion and its instrumentation APK on the USB-selected Galaxy. With the two feature grants enabled, run `python3 -B tools/verify_remote_screen.py --approve-capture-and-lock` from this directory. It opens the test APK’s generated screen and tone, checks a desktop tap and keyboard entry, and puts the phone to sleep to verify session teardown. USB drives the test. Screen data and remote input travel over Wi-Fi Direct.

## Using the optional PhoneBridge Phone dialer

Install the PhoneBridge Phone APK signed with the same application signing key and choose it as Android’s default phone app. It works without Companion. Desktop Mode, pairing, direct Wi-Fi and call-sharing preferences stay in Companion. **Settings → Calls** reports the local dialer connection and offers per-call sharing for a supported incoming video stream. The trusted desktop can run `companionctl device.dialer.probe` to verify its route through Companion to the default dialer. [PhoneBridge Phone](../phonebridge-phone/README.md)

### Choosing PC call audio devices

Select the phone you want under **Call audio**. During its desktop cellular call, the installed WirePlumber policy pauses other phones’ hands-free links to the PC speakers and microphone. You can leave a second phone paired for file transfers. Its call audio works normally again when the selected call ends or Companion disconnects. The policy leaves headset profiles, media playback, volume settings and the desktop ringtone unchanged.

The Galaxy and PC negotiate a Bluetooth Hands-Free Profile voice stream. WirePlumber connects its two directions to the PC microphone and playback device. This workstation was tested with a RØDE NT-USB Mini microphone and Technics EAH-AZ100 earbuds in stereo playback. Using the earbud microphone as well required a second Bluetooth hands-free stream and the adapter dropped one of the two links.

To pin a particular phone to PC devices, use `pactl list short sources` and `pactl list short sinks` to find their node names. With calls idle, run `python3 backend/voice_routes.py --phone PHONE_BLUETOOTH_ADDRESS --input MIC_NODE --output HEADPHONE_NODE`. It writes a per-phone WirePlumber rule and restarts the user's audio session manager. The rule survives restarts and leaves other streams under their existing audio policy. Use `--phone PHONE_BLUETOOTH_ADDRESS --remove` to remove it. Pairing for Calls is sufficient on the Galaxy. Media audio and contact access can be disabled for the PC in Android's Bluetooth settings.

## Development environment

The source is derived from the workstation's verified official Android CLI `empty-activity` project. Companion and Share have separate application IDs and share the Gradle project in this directory. The toolchain uses the checked-in Gradle 9.4.1 wrapper, AGP 9.2.1, Kotlin and Compose compiler 2.4.21, Compose BOM 2026.09.00, Material 3, OpenJDK 17 and Android Build Tools 37.0.0. The app targets API 37.0 and requires API 35 or newer. The shared transfer library builds its socket telemetry with Android NDK r28c (28.2.13676358). Install it with `android sdk install ndk/28.2.13676358`. The dependency catalog also pins OkHttp, Coroutines, Serialization, Room, KSP, DataStore and libphonenumber.

The machine used for verification has a Ryzen 9 7900 and 93 GiB RAM. Gradle has an 8 GiB heap, eight workers, parallel builds, and build and configuration caches. The Kotlin daemon has a 3 GiB heap. The persistent Fish configuration selects the full OpenJDK 17 installation and the Android SDK.

Run the following from the project directory in Fish.

```fish
source tools/40-android-development.fish
adb devices -l
set -l galaxy (python3 -B tools/galaxy_usb.py)
adb -s "$galaxy" shell id
adb -s "$galaxy" shell getprop ro.product.model
adb -s "$galaxy" shell getprop ro.build.version.sdk
android info
android sdk list
java -version
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb -s "$galaxy" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$galaxy" shell am start -W -n dev.localworkbench.phonebridge/.MainActivity
fish tools/verify.fish --paired
```

The verification script builds both APKs, checks signing, compares the installed package's SHA-256 with the host file, runs the hardware instrumentation suite, captures the Android UI, and saves the app-specific logcat and default dialer. It also runs the native desktop suite when a CMake build is present. Use `fish tools/verify.fish --paired-dialer` with PhoneBridge Phone selected and linked to exercise the signed call handoff. Use `fish tools/verify.fish` for an unpaired device. Each run has its own directory under `verification/`. Open the saved dashboard image to visually verify a UI change.

## Desktop build and recovery

The native C++ daemon and Quickshell share a per-user Unix socket. The backend guide covers the Fish build, local commands and data storage. The direct Wi-Fi report has the hardware results, upgrade behavior and a rollback to the installed pre-Wi-Fi milestone. [Native backend](backend/README.md) · [Direct Wi-Fi report](DIRECT-WIFI.md)

The protocol uses versioned JSON envelopes, timestamps, unique request IDs, acknowledgments and an operation journal. The paired phone authenticates with its Android Keystore key. Binary offers and commits are checked against their length and SHA-256. The Android platform defines which Telecom operations and call audio sources a third-party application can use. [Android TelecomManager](https://developer.android.com/reference/android/telecom/TelecomManager) · [Android call audio sources](https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#VOICE_CALL)
