# Android development instructions

- Develop locally on the CachyOS workstation in native Kotlin, Jetpack Compose and Material 3. Use current public Android APIs, the Gradle Kotlin DSL, the checked-in wrapper and stable dependencies. Keep compatible tool versions together in the version catalog.
- Use the installed official Android CLI and Android development skills. For library or CLI documentation, resolve the library with `npx ctx7@latest library` before using `npx ctx7@latest docs`. Follow the user's Context7 instructions and check official release notes when choosing versions. Keep private project data out of documentation queries.
- Use Fish-compatible host commands. Keep the Gradle, Kotlin and worker limits appropriate to the Ryzen 9 7900 and 93 GiB of RAM. Keep signing keys, SDK paths, Gradle caches and generated verification files outside version control.
- Build, sign, run unit tests and lint locally. Install and launch the app on the physical Galaxy S26 Ultra over USB ADB. Run the instrumentation suite there. Select the physical target using `tools/galaxy_usb.py`, which handles additional connected devices. Verify the USB transport, model and foreground activity before inspecting or interacting with the screen. Work only with this app and its test package.
- After UI changes, capture and actually view a fresh screenshot on the phone, inspect its app-specific hierarchy and logcat, and repeat the build/deploy/test cycle after fixes. Record the commands, results and any outstanding blockers.
- Use standard non-root USB ADB. Do not use emulators, wireless ADB, root, Magisk, Shizuku, bootloader unlocking, cloud execution or Android Studio GUI workflows. Obtain the user's approval for any required device-wide setting change. Do not inspect unrelated personal data or modify unrelated applications.
- Maintain local Git checkpoints for working milestones. Keep the Fish workflow and verified toolchain in the README up to date.
- Keep ADB in development tooling. Production pairing and data use pinned TLS over the negotiated Wi-Fi Direct group, with the PC as group owner. Bind sockets to the Wi-Fi network on both ends. PhoneBridge Phone is an optional, independent default dialer. Companion owns desktop trust, networking and integration preferences. Use the signature-protected local call service when that dialer is selected. Android Telecom owns cellular audio routing.
- Test personal-data features with synthetic fixtures unless the user specifically authorizes an on-device data test. Request feature access from the handset UI and keep the result visible in runtime capabilities.
- Immediately allow normal handling by the selected phone app during screening. A direct Wi-Fi link supports call signaling. Desktop cellular audio, answering-machine injection and exclusive ringing suppression have no standard Android Wi-Fi transport here.
- Back up the affected Quickshell files before installation. Verify the live widget log and restore manifest in addition to compiling the QML.

## File sharing

- Use generated files on the two USB-connected physical Galaxies. Verify NFC, saved-device discovery and both desktop directions. Record group-owner and client roles, source and destination SHA-256 values, and the actual sender and receiver UI.
- The file sender hosts the data network for transfers between phones. When the paired PC is carrying the desktop call connection, keep it as group owner in both desktop transfer directions. The sending phone still serves the file and enforces its approval preferences. Gate incoming and outgoing file data with the handset’s per-direction verification preferences. Restore the original app preferences after witnessed tests and require real system biometric success for a positive hardware test.

## Native CachyOS backend

- Build the C++23 daemon and CLI from `backend/` with CMake and Ninja. Run the direct-radio, authenticated protocol, private audio and media tests with `ctest --test-dir backend/build --output-on-failure --parallel 3`. Run `python3 -B backend/tests/direct_status.py` to check the physical P2P group, both direct routes, the bound listener and a fresh Galaxy acknowledgment.
- Run call scenarios on the fixtures' private D-Bus and PipeWire servers during quiet sessions. For headphone playback checks, select the identified desktop output explicitly and disable output fallback. Keep physical call controls deferred until a live test window is agreed.
- Install through `python3 -B backend/install.py` and verify the cumulative restore manifest with `python3 -B backend/install.py --verify-restore`. Reconnect the live widget and confirm that the paired phone acknowledges a status request after deployment.
