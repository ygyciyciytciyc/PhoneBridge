# PhoneBridge verification

**1 December 2026 · CachyOS and a physical Samsung Galaxy S26 Ultra SM-S948B**

PhoneBridge is installed, launched, and paired with the workstation. The Galaxy discovered the CachyOS service through Android NSD and exchanged authenticated commands over Wi-Fi. The user authorized local-network access for this run. Samsung Phone holds the default dialer role, and the handset has retained the phone audio route.

## Build and installation

| Check | Observed result |
| --- | --- |
| Host | AMD Ryzen 9 7900, 12 cores, 24 threads, 93 GiB RAM. OpenJDK 17.0.21.1. Official Android CLI 1.1.16919734. |
| Device | USB ADB transport, unprivileged shell UID 2000, SM-S948B, Android 17 / API 37, arm64-v8a |
| Native build | `:app:assembleDebug` and `:app:assembleDebugAndroidTest` succeeded. The final incremental build and checks took 6 seconds. |
| APK | `verification/phonebridge-debug.apk` · 34,909,291 bytes · verified APK Signature Scheme v2 debug signature |
| SHA-256 | `1b33319cf1e4e054a41251379be7fcdfd3175cb30d9dc11fa38002620e36820a`. The installed base APK returned the same digest. |
| Launch | `dev.localworkbench.phonebridge/.MainActivity` launched successfully. App logcat recorded startup on API 37 and successful TLS authentication. |
| Default dialer | `com.samsung.android.dialer` |
| Dashboard | The inspected 1440 × 3120 physical screenshot shows Connected, CachyOS, Phone Mode, Bluetooth permission status, the Phone audio route and the feature controls. The app hierarchy contains the expected labels and accessible navigation. |

The local `verification/` directory held the Gradle output, signing report, handset logs, UI hierarchy and screenshot. Git excludes these device records.

## Automated checks

| Suite | Result | Coverage |
| --- | --- | --- |
| JVM unit tests | 9 passed, 0 failed | Required protocol fields, replay window, private invitation addresses, presence inputs, stale heartbeat or desktop status, and exclusive-mode gating |
| Galaxy instrumentation | 8 passed, 0 failed | Dashboard navigation, malformed invitations, Android Keystore signatures, durable Room duplicate rejection, acceptance and rejection of TLS pins, synthetic Contacts and CallLog provider rows, and exposed VoIP notification semantics |
| Desktop tests | 11 passed, 0 failed | TLS pairing, reconnection, revocation from either peer, expired invitations, binary caching, atomic synchronization and deletion, duplicate command handling, HFP waiting-call dispatch, voicemail routing and recovery |
| Android lint | 0 errors, 14 warnings | Five dependency/version advisories, six Kotlin extension suggestions, one SDK/resource qualifier, one unused drawable and one review warning about the pinned trust manager. The pin-mismatch test exercised rejection on the phone. |
| Quickshell | 8 QML files compiled | The installed widget connected to the user service, the original preview IPC responded and the final reload produced zero new warnings or errors for the PhoneBridge widgets. |

The contacts and history instrumentation used isolated fixture providers. The local voicemail tests substituted synthetic PipeWire processes and asserted their target endpoints. The desktop TLS tests used an isolated trust store. The on-phone TLS test generated an ephemeral certificate independent of the workstation identity.

## Physical network checks

- The Galaxy and desktop established one trusted pairing through the user-approved PhoneBridge port. The final verification snapshot reported Wi-Fi, a 40 ms heartbeat round trip, an active desktop widget and no hands-free session.
- The phone listed the workstation in its own **Nearby** list after NSD resolved its advertisement.
- The phone acknowledged a device-status request and rejected a contact-sync request while that feature was off. The test did not read personal contacts.
- The phone continued heartbeating after the dashboard closed. Restarting only `phonebridge.service` produced a fresh authenticated heartbeat in **6.2 seconds** with the activity still closed. That heartbeat measured 15 ms. The route stayed `CONNECTED`, with handset audio.

The user added the single UFW rule for TCP 41846 from the Galaxy's current IP on `eno1`. The desktop user service is enabled at login. The four original Quickshell source files match the rollback copies byte for byte. All ten installed file hashes were checked against the combined restore manifest. [Workflow and rollback command](README.md)

## Acceptance items that still need a controlled physical session

| Item | Remaining verification |
| --- | --- |
| Locked cellular voice and HFP | Bluetooth, companion association, phone-state access and the screening role were outside this run's consent. The workstation reported no bound Galaxy HFP gateway. Answer, decline, DTMF, waiting, hold, handoff, audio recovery mid-call and the live screening deadline still need a real test call. The app contains a 390 ms fail-open screening timer. |
| Contacts, photos, history and ringtones | Contact and history parsing, protected history handling, binary transfer, caching and deletion have fixture coverage. A live provider-to-desktop sync, carrier-specific ringtone availability, and call-log authorization need separately enabled features. |
| Voicemail | The greeting and beep were tested against the simulated phone transmit path and recording against the receive path. Caller audibility, the recorded caller's voice, automatic answering, takeover, and fallback during a real call still need the paired HFP audio session. |
| Notifications, WhatsApp and Signal | Provider semantics have fixture coverage. Delivery, direct replies, cancellation, provider-specific action availability and permitted Accessibility controls still need individually authorized live tests. |
| Carrier video | Handset video rendering, receive-only upgrade handling, local camera consent and incoming-surface previews depend on an authorized InCallService and a compatible carrier session. These capabilities were unavailable in this run. |
| Lockscreen and recovery | The build keeps desktop-exclusive DND disabled. Samsung lockscreen behavior, Doze, actual reboot, abrupt Android process termination and recovery while a call is in progress still require hardware validation. |

The installed app can be used now for the authorized LAN connection. Live-call and voicemail acceptance remains open. See [the development and pairing workflow](README.md) for the corresponding feature controls.
