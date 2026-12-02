just ask AI twin
# PhoneBridge

Use a Galaxy’s SIM from your Linux desktop. PhoneBridge Phone handles the call on Android, Companion connects the phone to the PC, and the custom Quickshell bar shows the incoming and in-call controls. Bluetooth hands-free carries the call audio. Call controls, contacts and file transfers use an authenticated Wi-Fi Direct connection.

## What to install

| Release | Where it goes | What it does |
| --- | --- | --- |
| [PhoneBridge Phone 1.2](releases/PhoneBridge-Phone.apk) | Android handset with the SIM | Default phone app, keypad, incoming calls and in-call controls. Carrier video depends on the phone, SIM and operator. |
| [PhoneBridge Companion 1.1](releases/PhoneBridge-Companion.apk) | Same handset | Desktop pairing, call controls, phone contacts on the PC and file sharing. |
| [PhoneBridge Share 1.0](releases/PhoneBridge-Share.apk) | Any participating Android phone | Standalone file-sharing UI. On a phone with Companion installed, both UIs use the same sharing service. |
| [PhoneBridge Desktop](releases/PhoneBridge-Desktop-linux-x86_64.tar.gz) | CachyOS or Arch Linux, x86-64, Hyprland | Native daemon, command-line client, Wi-Fi and Bluetooth helpers, plus the complete Quickshell status bar and call popups. |

All three apps require Android 15 (API 35) or newer. A file-sharing-only phone can install Share by itself. For desktop SIM calls, install Phone and Companion on the handset that has the SIM.

## Set it up

1. **Install the Android apps.** Open the APKs on the handset and approve installation for the app you used to open them. With USB debugging enabled and one phone connected, you can instead run these commands from this folder.

   ```sh
   adb install -r releases/PhoneBridge-Phone.apk
   adb install -r releases/PhoneBridge-Companion.apk
   adb install -r releases/PhoneBridge-Share.apk
   ```

   Select **PhoneBridge Phone** under **Settings → Apps → Choose default apps → Phone app**.

2. **Install the desktop and start the bar.** Install the runtime packages listed in the desktop guide. On a fresh setup, run the following in a terminal inside Hyprland. The last command opens the ringing card so you can check the bar before making a call.

   ```sh
   tar -xzf releases/PhoneBridge-Desktop-linux-x86_64.tar.gz
   python3 PhoneBridge-Desktop/install.py
   systemctl --user daemon-reload
   systemctl --user import-environment WAYLAND_DISPLAY XDG_CURRENT_DESKTOP HYPRLAND_INSTANCE_SIGNATURE
   systemctl --user enable --now phonebridge.service phonebridge-bar.service
   "$HOME/.local/bin/phonebridge-bar" ipc call call-previews play incoming-voice
   ```

   If your session already runs the custom bar, use its existing instance. The desktop guide covers switching launchers and Hyprland autostart. A copy is also inside the archive as `README.md`. [Desktop installation, preview and troubleshooting](packaging/desktop/README.md)

3. **Pair over Wi-Fi Direct.** On the phone, open **Companion → Direct Wi-Fi → Find nearby desktops**. Open the battery/phone button on the bar, choose **Pair phone → Wi-Fi Direct** and select the handset. Select the PC on the phone and accept the connection. In the desktop panel choose **Pairing code**, then scan or paste that invitation on the phone.

4. **Turn on calls and contacts.** Enable **Desktop Mode** and **Settings → Calls → Cellular calls** in Companion. On the PC run `~/.local/bin/companionctl calls.arm '{"enabled":true}'`. For contacts, enable **Settings → Data sync → Contacts** on the phone and tap **Sync enabled data now**.

5. **Connect PC audio.** Pair the phone with the PC in Android’s Bluetooth settings, enable **Calls** for the PC, then pick the handset under **Call audio** in the bar’s phone panel. Ring the SIM from another phone. Answer on the desktop and check both the PC microphone and playback device. The desktop guide includes device selection for a USB mic and Bluetooth earbuds.

## Share a file

Open **PhoneBridge Share → Send files**, choose your files and select the receiver. For a first phone-to-phone transfer, open **Receive files** on the other phone and touch their backs together. Choose **Always** at the trust prompt if you want to save that phone. After that, each phone can choose **Find saved devices with Bluetooth** in Sharing settings, including background availability. The desktop has a **Bluetooth discovery for saved phones** switch on its connection page. A paired phone and PC exchange their discovery key over Wi-Fi Direct.

Bluetooth finds nearby saved devices. The files travel over Wi-Fi Direct, and the progress screen reports transfer speed in bits per second. Transfers to a connected PC reuse its existing group so the desktop call connection can stay up. Received files are in **Downloads/PhoneBridge**. [Sharing modes and approvals](phonebridge/FILE-SHARING.md)

## Source map

| Folder | Contents |
| --- | --- |
| [phonebridge-phone](phonebridge-phone/) | Complete Android dialer project, Gradle wrapper, resources and tests. |
| [phonebridge](phonebridge/) | One Gradle project containing [Companion](phonebridge/app/), [standalone Share](phonebridge/share/) and their [shared library](phonebridge/sharing/). |
| [phonebridge/backend](phonebridge/backend/) | Current C++ desktop daemon and CLI, radio and audio helpers, and tests. The earlier Python desktop implementation is also included in [phonebridge/desktop](phonebridge/desktop/). |
| [quickshell](quickshell/) | The custom shell, complete status bar, call cards, preview picker, QML, scripts, artwork and sounds. The bar starts from [shell.qml](quickshell/shell.qml). |
| [packaging](packaging/) | Rebuild script, per-user desktop installer, launcher, systemd units and setup guide. |
| [source-history](source-history/) | Offline Git bundles for both original source repositories, the original call-card bindings as a reverse patch and the bar’s historical maintenance scripts. |
| [releases](releases/) | Installable Android and Linux releases, checksums and copies of the previously device-tested builds. |

## Build from source

**Android.** Install JDK 17, Android SDK Platform 37 and Android SDK Build Tools 37.0.0. Set `ANDROID_HOME` to the SDK location, or set `sdk.dir` in a local `local.properties` in each project. From the root of this snapshot run the following in a POSIX shell. Gradle can download its pinned distribution and dependencies on the first run.

```sh
(cd phonebridge-phone && ./gradlew :app:assembleRelease)
(cd phonebridge && ./gradlew :app:assembleRelease :share:assembleRelease)
```

Find the unsigned files in each module’s `build/outputs/apk/release/` directory. Sign all three with the same Android key using the SDK’s `apksigner`. Phone and Companion use signature-protected permissions, and co-installed Share delegates to the matching Companion. For local development, replace `assembleRelease` with `assembleDebug` in all three tasks and build using the same user account.

**Desktop.** Install the runtime packages in the desktop guide plus `base-devel cmake ninja pkgconf`. These commands build the daemon and CLI and package them with the complete bar.

```sh
cmake -S phonebridge/backend -B build/native -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/native
python3 packaging/build-desktop.py build/native build/PhoneBridge-Desktop-linux-x86_64.tar.gz
```

For the integration tests, the project pins its WebSocket and D-Bus fixture dependencies. With the system `python-cryptography` package installed, run these commands from the snapshot root.

```sh
python3 -m venv --system-site-packages build/test-python
build/test-python/bin/python -m pip install -r phonebridge/desktop/requirements.txt
cmake -S phonebridge/backend -B build/native -DCOMPANION_TEST_PYTHON="$PWD/build/test-python/bin/python"
ctest --test-dir build/native --output-on-failure
```

To inspect either original Git history offline, run `git clone source-history/phonebridge.bundle build/history-companion` or `git clone source-history/phonebridge-phone.bundle build/history-phone` from the snapshot root.

## Which builds are these?

The three top-level APKs are non-debuggable release variants signed with the same **development certificate** as the installed test apps. This preserves upgrades and the apps’ signature checks on the existing phones. The certificate’s SHA-256 fingerprint is `c9b6d4c8f9de816c5446a1174a0564c7ed4ef7bed239c14d02f23a3b7fe086d7`. For your own public distribution, use a signing key you control for all three apps. Android requires the original signing identity for an in-place update.

The exported bar uses bundled helper paths and a configurable weather location. Its ringing and in-call layouts match the installed bar. The packaged QML selects controls from the current call session when switching between previews and a carrier call. [Original call-card bindings](source-history/quickshell-original-call-bindings.patch)

All seven native desktop tests passed. On an isolated Wayland desktop, the installed bar acknowledged an incoming test call. Clicking **Answer** and **End call** on its rendered cards delivered both commands to the simulated handset over the authenticated connection.

The [device-tested builds](releases/device-tested/) preserve the Android APKs and desktop executables used on the Galaxy and PC. The top-level desktop release was freshly compiled from the source snapshot. The [earlier builds index](releases/archive/README.md) lists the other preserved APKs and native deployments. Run `(cd releases && sha256sum -c SHA256SUMS)` to check the release files. The two source histories end at `87cb422` (Companion, Share and desktop) and `dcdd85d` (Phone).
