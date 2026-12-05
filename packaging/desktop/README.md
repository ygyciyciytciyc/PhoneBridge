# PhoneBridge Desktop

Choose the standalone **PhoneBridge** application or the custom Quickshell bar. Both use the same native daemon, saved pairing, contacts, messages, call controls, voicemail, ringtone settings and Sharing page. Install the interface in the graphical account that owns your audio devices.

Open **Sharing** in PhoneBridge or in the bar’s phone/battery popup. Use **Files** to send files, see transfer speed or open your received folder. Under **Devices**, turn Bluetooth discovery on or off, connect to a nearby saved phone over Wi-Fi Direct, or set your PC’s sharing name.

Choose **Settings → File transfer engine → Enhanced** to enable the paired file listener on TCP port `43892`. Select Enhanced in each phone’s Sharing settings and enter the desktop interface address shown under **Sharing → Files** for LAN, Ethernet, Wi-Fi or USB tethering. For cable-only transfers, use **Connect USB cable** on the PC and phone and approve the Android prompt. Use **Classic** for the original transfer engine.

Under **Sharing → Files → When devices move apart**, choose whether a nearby transfer can resume over the internet and how this PC handles metered connections. Internet continuation starts on and asks before using metered data. Calls stay on their existing connection.

For clipboard sharing, pair the phone and choose **Sharing → Clipboard → Allow clipboard**. Start two-way auto-sync from Share on the phone. The PC does not watch the clipboard until an authorized phone starts a session. Choose **Turn off** in the popup to revoke access.

You can open Sharing directly with `phonebridge-desktop --sharing`, or use `phonebridge-bar ipc call phone-companion sharing` when the packaged bar is running.

## Install on CachyOS or Arch Linux

The standalone app uses Qt and the freedesktop notification service in your graphical session. GNOME Shell and KDE Plasma provide that service. On Hyprland and other standalone compositors, use your preferred notification daemon. The optional custom bar uses Quickshell on Hyprland. The shared backend needs a Wi-Fi Direct capable adapter managed by NetworkManager and PipeWire with WirePlumber. Bluetooth hands-free support on the PC is needed for PC call audio, and clipboard sync uses Wayland. The x86-64 binaries were built on CachyOS with Qt 6.12 and the bar was checked with Quickshell 0.3.2.

1. Install the shared runtime packages on an up-to-date system. Pacman will skip packages you already have.

   ```sh
   sudo pacman -S --needed qt6-base qt6-declarative qt6-wayland qt6-svg qt6-5compat qt6-multimedia \
     libdatachannel libsoup3 libphonenumber openssl sqlite libpipewire libpulse gstreamer libsndfile \
     pipewire pipewire-pulse wireplumber bluez bluez-utils networkmanager wpa_supplicant dnsmasq iw iproute2 \
     fuse3 xdg-utils xdg-user-dirs wl-clipboard python python-gobject python-dbus python-cryptography qrencode zenity libusb mpv ffmpeg gst-plugins-good
   ```

   For the standalone app, also install `sudo pacman -S --needed pyside6 libnotify`. For the bar, install `sudo pacman -S --needed quickshell`.

   On a fresh system where NetworkManager will manage Wi-Fi, enable the radio services with `sudo systemctl enable --now NetworkManager.service bluetooth.service`.

2. From the extracted `PhoneBridge-Desktop` directory, check the package and install it. Run the installer from a terminal in your graphical session. Choose `standalone` or `bar` for the interface you want. If the daemon is already installed and working, add `--ui-only` to register just the new interface.

   ```sh
   sha256sum -c FILES.sha256
   python3 install.py --frontend standalone
   systemctl --user daemon-reload
   systemctl --user import-environment DISPLAY WAYLAND_DISPLAY XDG_CURRENT_DESKTOP
   systemctl --user enable --now phonebridge.service
   ```

   In Hyprland also run `systemctl --user import-environment HYPRLAND_INSTANCE_SIGNATURE` for the daemon’s lock check. On a fresh full installation, run `systemctl --user try-restart wireplumber.service` between calls to load the call-audio policy.

3. **Standalone app.** Start the listener at login and open the window from your applications menu or a terminal.

   ```sh
   systemctl --user enable --now phonebridge-desktop.service
   "$HOME/.local/bin/phonebridge-desktop"
   ```

   Closing the window keeps the app listening. Each call gets a desktop notification that updates as it rings, connects, goes on hold, requests video or ends. On desktops with notification buttons, you can answer, decline or end the indicated call directly. Select the notification to open its full controls. You can also use **PhoneBridge → Show call** inside the app.

   File transfers update in place with their direction, progress, speed, route and final result. Select one to open Sharing or cancel an eligible outgoing transfer. Mirrored phone alerts open Messages. Call reminders and previews use the same notification service. Your desktop controls placement, appearance and Do Not Disturb. If no service is running, a regular Qt window presents the updates and actions. Use **PhoneBridge → Quit PhoneBridge** to stop listening. [Desktop Notifications Specification](https://specifications.freedesktop.org/notification/latest/protocol.html)

   **Quickshell bar.** If you selected `--frontend bar`, enable the bar’s user service.

   ```sh
   systemctl --user enable --now phonebridge-bar.service
   "$HOME/.local/bin/phonebridge-bar" ipc call call-previews play incoming-voice
   ```

   An incoming-call preview should appear under the clock. Open the battery/phone button to see the companion panel. To preview the active-call controls, run the same command with `live-voice`. Use `"$HOME/.local/bin/phonebridge-bar" ipc call call-previews picker` to open the full preview menu.

   Keep one PhoneBridge interface running per session. When switching, stop its previous login service with `systemctl --user disable --now phonebridge-bar.service` or `systemctl --user disable --now phonebridge-desktop.service`. If you start a custom bar through your dotfiles, manage that startup entry there. The Quickshell transfer card appears below the clock alongside call controls and can open Sharing or cancel an eligible outgoing transfer.

   For the original dotfiles installation, run `python3 -B phonebridge/backend/install.py --transfer-notice-only` from the source checkout. This backs up the affected widget files and adds the transfer card to the running custom bar. A full backend upgrade takes effect when you restart `phonebridge.service` between calls.

   On a Hyprland setup that manages its own autostart, check `systemctl --user is-active graphical-session.target`. If it reports `inactive`, put this startup entry in your Hyprland configuration so PhoneBridge receives the session’s Wayland display at each login. Use `phonebridge-desktop.service` for the standalone app or `phonebridge-bar.service` for the bar.

   ```ini
   exec-once = sh -c 'systemctl --user import-environment WAYLAND_DISPLAY XDG_CURRENT_DESKTOP HYPRLAND_INSTANCE_SIGNATURE && systemctl --user start phonebridge-bar.service'
   ```

The full installer puts versioned releases in `~/.local/lib/phonebridge/releases/` and links the current one at `~/.local/lib/phonebridge/current`. It registers the selected interface and the shared daemon. It supplies the daemon’s audio helpers under `~/.config/quickshell/CallApp/`, filling missing assets when a custom widget already exists. It keeps existing dotfiles, pairing data and audio preferences. It prints a backup path when it replaces a previous launcher or unit.

These are the two call cards rendered by the packaged bar with a test caller.

| Incoming SIM call | Active SIM call |
| --- | --- |
| ![Ringing card with Answer and Decline](images/incoming-call.png) | ![Active call with controls and End call](images/active-call.png) |

## Remote phone control

The standalone and bar installations include **PhoneBridge Remote Control** and the `phonebridge-remote` launcher. Install PySide6, PyGObject, GStreamer base/good/bad plugins, gst-libav and the decoder plugin for your GPU. The viewer uses the desktop’s normal audio output and shows which H.264 decoder produced the picture.

Connect the paired handset over Wi-Fi Direct. In the phone’s **PhoneBridge → Remote control** page, choose playback audio or remote input if desired, tap **Share screen**, and approve Android’s prompt. Open the handset from **PhoneBridge Remote Control** on Linux. Closing the window or locking the phone ends that share.

## Wireless webcam and microphone

Install the standalone receiver with `python3 install.py --frontend webcam`. It has its own application launcher, **PhoneBridge Webcam**. On CachyOS it uses PySide6, PyGObject, NetworkManager, GStreamer WebRTC, libnice, the GStreamer good/bad/base and libav plugins, PipeWire and v4l2loopback. Install `gst-plugin-rsrtp` for AV1. Load the loopback module before a camera session.

```sh
sudo modprobe v4l2loopback devices=1 video_nr=42 exclusive_caps=1 'card_label=PhoneBridge Webcam'
```

In the Android **PhoneBridge Webcam** app, choose the inputs and format, then tap **Start session**. Open the desktop receiver and enter the code. If the phone is using an existing Wi-Fi Direct group, paste **Copy connection details** or join that group and enter the displayed address. Keep the handset app open. In OBS, Discord or a conferencing app, select **PhoneBridge Webcam** as the camera and **PhoneBridge Microphone** as the input after streaming starts. The desktop restores the previous Wi-Fi connection when the session ends.

## Connect a phone

1. Install **PhoneBridge Phone** and **PhoneBridge Companion** on the handset. Select PhoneBridge Phone in **Settings → Apps → Choose default apps → Phone app**.
2. In Companion, open **Direct Wi-Fi → Find nearby desktops** and grant Nearby devices access. On the PC, open PhoneBridge or the battery/phone panel and choose **Pair phone → Wi-Fi Direct**, and select the handset. Select the PC on the phone and accept the connection prompt. The PC owns this group.
3. Choose **Pairing code** in the desktop panel. Scan the displayed invitation with the handset or paste the invitation into Companion’s pairing screen. Confirm that the panel reports **Connected**.
4. In Companion, enable **Desktop Mode** and **Settings → Calls → Cellular calls**. The Calls page should show **PhoneBridge Phone · Connected**. To see the handset’s contacts on the PC, enable **Settings → Data sync → Contacts**, grant Contacts access, and tap **Sync enabled data now**.
5. Turn on live desktop call controls. This setting persists across restarts.

   ```sh
   "$HOME/.local/bin/companionctl" calls.arm '{"enabled":true}'
   "$HOME/.local/bin/companionctl" status
   "$HOME/.local/bin/companionctl" device.dialer.probe
   ```

   Look for `widget`, `connected`, and `callsArmed` set to `true` in the status. Ring the handset from another phone to try a live notification. For handset ringing suppression, the existing daemon requires an awake, unlocked Hyprland session and confirmation that the incoming call controls are visible. In the standalone app this confirmation comes from the foreground call view. The handset continues its normal ringing when a desktop notification alone is pending.

### Let a saved phone host the connection

A paired phone can host files, contacts, notifications and call controls while the PC stays on its usual Wi-Fi. This option needs an adapter that supports two simultaneous stations, the `iputils` and `ufw` packages, and a working PC-hosted pairing. Enable background Bluetooth discovery in the phone's sharing settings if it should reconnect while the app is closed.

Between calls and transfers, run the following in Bash from the extracted `PhoneBridge-Desktop` directory. Replace `wlan0` with the regular wireless interface shown by `iw dev`. The two installers use administrator privileges to set up per-user sockets and let the phone reach the TLS port on the dedicated station. Run the preference command as your desktop user.

```bash
sudo sh support/install-owner.sh "$(id -u)" wlan0
sudo sh support/install-phone-client.sh "$(id -u)"
profile=$(cat "${XDG_STATE_HOME:-$HOME/.local/state}/phonebridge/p2p-profile")
python3 bin/wifi_p2p.py prefer-phone-owner "$profile"
systemctl --user restart phonebridge.service
```

To return to PC-hosted groups, use `prefer-desktop-owner` with the same profile and restart the user service. Saved pairing survives the change.

## Hear and speak through the PC

Pair the handset with the PC under Android’s **Bluetooth** settings and enable **Calls** for the paired PC. In the desktop companion panel under **Call audio**, select the handset. With the phone connected over Wi-Fi Direct, the panel should show **Bluetooth hands-free connected**. If your PC uses wireless stereo earbuds, a separate USB or wired microphone lets the earbuds stay in stereo playback. A RØDE microphone and Technics earbuds were used for the two-way voice test.

The installed WirePlumber policy reserves the PC microphone and playback for the phone selected under **Call audio** during its desktop cellular call. A second phone can stay paired for Bluetooth sharing. Its normal call routes return after the selected call ends. Install or restart the audio policy between calls.

If you maintain a custom bar with its own `~/.config/quickshell/CallApp/ringtone_audio.py`, the installer preserves your copy. Compare it with the packaged `quickshell/CallApp/ringtone_audio.py` to bring the updated incoming-call playback into your customization. Installations using the packaged bar and its linked audio helpers pick up the update automatically.

To pin the microphone and speakers on a system with several audio devices, find their names with `pactl list short sources` and `pactl list short sinks`. Find the paired phone address with `bluetoothctl devices Paired`. Substitute your own values below. The helper restarts WirePlumber, so run it between calls.

```sh
python3 "$HOME/.local/lib/phonebridge/current/bin/voice_routes.py" \
  --phone 'AA:BB:CC:DD:EE:FF' --input 'YOUR_MIC_SOURCE' --output 'YOUR_PLAYBACK_SINK'
```

## If something is missing

| Symptom | What to check |
| --- | --- |
| The preview command cannot find a running instance | Launch `~/.local/bin/phonebridge-bar` in a Hyprland terminal or inspect `journalctl --user -u phonebridge-bar.service -b`. When running the original dotfiles copy, target that copy with `qs --path "$HOME/.config/quickshell/shell.qml" ipc call call-previews picker`. |
| Previews work but real calls do not appear | Check `companionctl status`, the default Android phone app, **Desktop Mode**, **Cellular calls**, and `callsArmed`. The backend log is available with `journalctl --user -u phonebridge.service -b`. |
| The devices see each other but fail to connect | Check that NetworkManager manages a Wi-Fi adapter with P2P support. If UFW filters the group, the included helper opens DHCP and port 41846 on that interface only. For an adapter called `wlan0`, run `fish support/firewall.fish allow 'p2p-wlan0+'` from the extracted directory. Substitute your adapter from `iw dev`. Use `remove` in place of `allow` to undo it. |
| The call card works but audio stays on the phone | Check that Android has enabled **Calls** for the PC, select the paired handset under **Call audio**, and inspect the PC microphone and playback device. |
| An unrelated tile is empty | The bar includes the custom clock, weather and other widgets. Optional integrations include ML4W desktop actions, SwayNotificationCenter, GNOME calendar data and Pear media. The phone panel and call cards use the bundled widget and daemon. |

The weather widget defaults to Berlin. Its location, latitude, longitude and time zone can be set for the bar process using `PHONEBRIDGE_WEATHER_LOCATION`, `PHONEBRIDGE_WEATHER_LATITUDE`, `PHONEBRIDGE_WEATHER_LONGITUDE`, and `PHONEBRIDGE_WEATHER_TIMEZONE`. Quickshell also documents how to address an IPC handler from a terminal. [Quickshell IPC reference](https://quickshell.org/docs/v0.3.1/types/Quickshell.Io/IpcHandler/)

**Devices → Backups** opens the versioned backup window in both desktop interfaces. Install the distribution's restic package to create and open encrypted format 2 repositories. The window also launches with `phonebridge-backups`.
