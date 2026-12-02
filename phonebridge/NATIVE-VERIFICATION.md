# PhoneBridge desktop backend verification

**1 December 2026 · CachyOS · Galaxy S26 Ultra SM-S948B**

The enabled `phonebridge.service` is running the native C++ daemon. The physical Galaxy reconnected over encrypted Wi-Fi with its existing identity. The real Quickshell phone widget subscribed and the handset acknowledged a fresh status request. During this run the only audible hardware test was a short beep directed to the Technics EAH-AZ100 headphones on the desktop. Live call control is deferred.

## Installed build

| Check | Result |
| --- | --- |
| Host build | C++23, CMake, Ninja, ccache and RelWithDebInfo on the Ryzen 9 7900 with 93 GiB RAM. Both the daemon and CLI linked successfully. The final compiler log contains zero warnings. |
| Runtime libraries | Qt 6.12.0, libsoup 3.8.1, PipeWire 1.6.11, GStreamer 1.28.9 and SQLite 3.54.1. The daemon uses Qt/GLib D-Bus, libsoup WebSockets and the existing desktop audio workers. |
| Daemon | Build artifact `backend/build/cachyos-companiond`. Installed at `~/.local/lib/phonebridge/releases/9422cc0af1d47ced72c1/cachyos-companiond`. The running executable matched the local build, SHA-256 `9422cc0af1d47ced72c10b7cb03e89a5380e583ca7f12e6bb2dc66becd988ac9`. |
| Startup | `phonebridge.service` enabled, `companion.service` available as an alias, zero automatic restarts reported since activation. The local client is `~/.local/bin/companionctl`. |
| Android | USB confirmed SM-S948B and API 37. Samsung Phone holds the default dialer role. The existing signed application handled this desktop release. The [handset verification report](VERIFICATION.md) records the APK digest and Android test results. |

## Physical checks

| Check | Observed on the workstation or Galaxy |
| --- | --- |
| Network | One trusted identity. The Galaxy reconnected over Wi-Fi on TLS port 41846. Its reported latency was 37 ms, its last heartbeat was 3.97 seconds old, and a new device-status command received a positive acknowledgement. |
| Calling state | Zero active calls, voicemail idle, live call controls deferred, desktop-exclusive mode off. The workstation advertises the Bluetooth Hands-Free role. The Galaxy had no active HFP gateway or call-audio stream. |
| Desktop sound | PipeWire reported usable input and output. A short beep played through an explicitly targeted Technics EAH-AZ100 output at 10% volume. Output fallback and stream reconnection were disabled for that playback. |
| Desktop UI | Quickshell responded on its phone-widget IPC with zero new CallApp warnings after its configuration loaded. Five changed QML components and two widget Python modules compiled. The ringtone settings were also rendered using the installed theme and visually inspected. |
| Pear Desktop | The installed local API advertised queue, search and seek support. Playback ownership and restoration were tested with a private player fixture. |
| Idle cost | In an eight-second connected idle sample, the daemon consumed no measurable process CPU ticks and used 49.1 MiB RSS. Across 50 local read-only status commands the median round trip was 0.047 ms and the 95th percentile was 0.081 ms. |

Device status, timing measurements, screenshots and logs for this run were saved in the local `verification/native/` directory. Git excludes these records.

## Automated desktop checks

All **6 of 6** CTest suites passed in **24.44 seconds**. The Python helpers and integration fixtures also passed the offline Ruff checks.

| Suite | Coverage |
| --- | --- |
| Native core | 35 assertions covering protocol freshness, command persistence, SQLite transaction visibility, scoped assets, device choice, ringtone and greeting priorities, message export, unread state, retention and storage limits. |
| Authenticated LAN | A loopback client used real TLS and a test identity. Verified pairing, revocation, heartbeat expiry, UI resubscription during a call, synthetic call controls, Android snapshots, notification actions and replies, and rejection of duplicate dial attempts. Verified that local call history survived restart and reconciled with a later Android system entry. A synthetic incoming event reached a subscribed widget client in 0.23 ms. |
| Virtual duplex and voicemail | A private PipeWire server carried independent signals in both directions. The greeting and beep were measured on the simulated phone uplink. The recording contained the return signal and excluded the desktop microphone. The resulting WAV contained 47,104 frames at 48 kHz, RMS 0.1266. Verified message persistence, interrupted recording recovery, and a 20.1-second ringtone preview. |
| Isolated HFP | The production D-Bus adapter issued discovery, pairing and HFP profile commands to a private fixture. Verified gateway identity, dial, answer, reject, hangup, DTMF, call swapping, conference, and recovery after the fixture's BlueZ and PipeWire telephony services restarted. |
| Pear playback | Verified queued-song selection, starting at 240 seconds, cancellation, restoration of playback volume, and cached fallback. |
| MPRIS playback ownership | Verified pause and resume, manual track changes during a call, and recovery of a previously paused player only when its D-Bus owner and track still match. |

## Physical acceptance still open

The next carrier session covers physical Bluetooth pairing, the handset call permissions and screening role, and a real second caller. That session is needed to verify locked-phone ringing and fallback, actual microphone and headphone audio, device switching during a call, DTMF, and whether the caller hears the voicemail greeting and beep and leaves a usable message. Desktop-exclusive suppression remains disabled pending recovery tests. Live personal contacts, call logs, notification actions, WhatsApp, Signal and carrier video also require their respective handset access and compatible provider sessions. No carrier call was placed or answered during these tests.

## Rollback

A complete pre-change copy of the widget and service is in `verification/native-backup/`. The cumulative rollback manifest covers 11 installed paths. Its live hashes passed verification. The rollback routine also restored the original bytes and permission modes and removed added files in a temporary installation. The live desktop continued running through that exercise.

To restore the previous desktop service and widget, run this from the PhoneBridge project root. Pairing data and received voicemail stay in the user's data directory.

```fish
python3 -B backend/install.py --restore-original
```

[Development, deployment and rollback guide](backend/README.md)
