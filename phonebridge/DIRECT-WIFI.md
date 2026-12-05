# PhoneBridge Wi-Fi Direct

A trusted Galaxy can host the direct group for files, contacts, notifications and call signaling. Bluetooth HFP still carries cellular voice. The existing PC-hosted connection remains available for initial enrollment, older builds and rollback. Neither mode listens on the regular Wi-Fi or Ethernet interface.

## Phone-owned group on CachyOS

The optional station helper creates `pb-share0` on the same adapter as the regular WLAN. The phone hosts its private WPA2 group at `192.168.49.1`. The desktop pins its TLS listener to `192.168.49.250%pb-share0:41846`, accepts only the selected saved phone, and installs one host route to that phone. Group credentials are derived from the existing pair key. No pairing secrets or contents go over Bluetooth advertisements. Another use of either direct address prevents activation. A radio that cannot run two stations simultaneously keeps its regular connection.

After the existing PC/phone pairing and owner-helper installation, run `sudo sh backend/wifi/install-phone-client.sh (id -u)` in fish on the PC. In Bash use `$(id -u)`. To opt in for the selected saved phone, run `python3 -B backend/wifi/wifi_p2p.py prefer-phone-owner (cat ~/.local/state/phonebridge/p2p-profile)` in fish. To revert use `prefer-desktop-owner` in the same command and restart the user service when no calls or transfers are active. Switching roles preserves the trusted desktop identity. Background return uses the phone's **Bluetooth discovery → Also in the background** setting. The default route, regular Wi-Fi profile and audio volume are left alone.

To disable the optional system component, revert the preference, then stop and disable `phonebridge-client@<uid>.socket` and stop its service. The one optional UFW rule can be removed with `sudo ufw delete allow in on pb-share0 proto tcp from 192.168.49.1 to 192.168.49.250 port 41846`. The udev rule applies only to `pb-share0`.

### A saved phone is nearby but does not reconnect

On CachyOS, `systemctl --user is-active phonebridge.service` checks the backend. In `companionctl status`, `widget` reports whether the bar is attached and `connected` reports whether the phone has authenticated. In `companionctl files.discovery`, a nearby phone means the PC heard that handset's Bluetooth advertisement. The handset must also hear the PC before it can form the phone-owned Wi-Fi group. The dedicated station service normally goes idle when there is no group.

On one physical return the S26 kept advertising after Android had forcibly stopped Companion's scan. In Companion 1.8.1 and Share 1.7.1, a minute without a recognized advertisement triggers a new filtered scan when discovery is enabled. On the 1.8 developer preview, relaunching Companion recovered this connection while the desktop backend stayed running. Existing pairing and Wi-Fi profiles can be left in place.

## PC-owned group and initial pairing

NetworkManager and Android's Wi-Fi Direct manager negotiate this group. Its pinned TLS listener binds to `10.77.42.1:41846` on the generated P2P interface.

When a connected phone lends its radio to a nearby clipboard or file transfer, it reserves the paired desktop before leaving. Once the phone releases the other group, authenticated Bluetooth discovery coordinates when to rejoin the saved desktop group and on which channel. Clipboard contents and the restored desktop session use Wi-Fi Direct. To exercise this on both USB-connected Galaxies, run `python3 -B tools/verify_phone_clipboard.py --return-rounds 3` from the Companion project.

In the phone’s **Direct Wi-Fi** page select **Find nearby desktops**, then choose the PC. Select the phone under **Wi-Fi Direct** in the desktop widget. First-time pairing also requires accepting the desktop identity in Companion. To verify the actual group and a fresh signed reply, run `python3 -B backend/tests/direct_status.py` from the Companion project.

A firewall that filters the P2P interface needs DHCP requests from UDP port 68 to 67 and TLS from `10.77.42.0/29` to `10.77.42.1` on TCP port 41846. On this workstation the group interface changes suffix when a group reforms. The interface pattern `p2p-wlan0+` covers those suffixes. The setup helper accepts the same pattern for removing the two rules.

## Archived access-point installation

The measurements, setup commands and rollback instructions below describe the earlier infrastructure access-point build.

Verified on 1 December 2026 on the CachyOS workstation and the USB-connected Galaxy S26 Ultra SM-S948B running Android API 37. The PC hosts a WPA3-Personal access point. The Galaxy reaches the desktop’s Wi-Fi radio in one wireless hop and retains its existing PhoneBridge trust. Ethernet on `eno1` is the workstation’s internet uplink.

## Physical verification

| Check | Observed result |
| --- | --- |
| Radio association | The Galaxy's BSSID matched the PC AP interface. The station reported associated and authorized, using WPA3-SAE. |
| Current radio | MediaTek MT7922 with the mt7921e driver. The Galaxy negotiated Wi-Fi 6 at 5180 MHz on channel 36, 80 MHz wide. Both measured PHY rates were 1200.9 Mb/s. These are radio link rates. Application throughput was not measured. |
| Routing and service | CachyOS bound the TLS listener to `10.77.42.1%wlan0:41846`. The Galaxy connected at `10.77.42.6`. The Linux route had no gateway, Android had an on-link route for `10.77.42.0/29`, and the running Quickshell widget received a fresh authenticated device status. A sampled application heartbeat round trip was 28 ms. |
| Recovery | After restarting the desktop service, the paired app reauthenticated on the same radio and acknowledged fresh status in 6.5 seconds, including the first measured heartbeat. The Galaxy also acknowledged two status requests six seconds apart with the app in the background. |
| Quiet operation | Live desktop controls were disarmed, zero calls were active, and Samsung Phone held the default dialer role. Testing used status messages, app-local fixtures and an isolated desktop audio graph. |
| Build and installation | The Gradle wrapper built both APKs. The signed debug APK installed successfully over USB. Its SHA-256 matched the installed base APK. |
| Automated checks | Six Kotlin unit tests, eight Galaxy instrumentation tests and six native test suites passed. Android lint completed with 14 warnings and zero errors. |
| Visual and runtime checks | The inspected phone screenshot and app-only UI hierarchy showed **Connected**, **Direct Wi-Fi**, **Wi-Fi 6** and **Samsung Phone**. App-specific logcat recorded successful TLS authentication. The desktop Wi-Fi QR decoded to its saved WPA3 profile and had owner-only permissions. |
| Backups | A pre-migration Git checkpoint, the previous signed APK and the prior Wi-Fi profile are retained. The rollback manifest matched all 12 managed software paths. A temporary restore test reproduced their original contents and permissions. |

The desktop media fixture now waits for recorded playback recovery before it exits. This corrected a timing failure seen during full-workflow verification.

The Wi-Fi 7 helper is installed from this project, together with the signed CachyOS hostapd 2.12 package. Its per-user systemd socket is enabled and mode 0600. A live request on the current MT7922 confirmed the helper exits successfully without taking over the Wi-Fi 6 radio. The distribution’s actual hostapd parser accepted the generated 5 and 6 GHz 802.11be configurations. The physical Wi-Fi 7 negotiation must be checked after the replacement card arrives.

The radio measurements, logs, screenshot and debug APK for this run were saved in the local `verification/direct-wifi/` directory. Git excludes these records.

## Using it

The access point starts with the enabled PhoneBridge service. The Galaxy has already saved the network. To join another phone, open the desktop battery/phone widget, choose its connection page and select **Wi-Fi code**. Scan it through Android Wi-Fi settings. Then select **Pairing code** and confirm the desktop in PhoneBridge. The Wi-Fi code contains the network password. The separate pairing invitation expires after three minutes.

Android's **Direct Wi-Fi** page reports the negotiated generation and frequency. The app binds its WebSocket to the Wi-Fi network that owns an assigned address and a direct route to the desktop. The native server also restricts its listening interface, its address and its client subnet. Certificate pinning and Android Keystore challenge signing identify the trusted devices. The app does not open a parallel bridge on the household LAN or mobile data. Android chooses its own internet connection separately. [Android Network API](https://developer.android.com/reference/android/net/Network#getSocketFactory())

Call events and authorized controls use this network. Android reserves access to the carrier call's audio for privileged applications. With Samsung Phone as the default dialer, PhoneBridge cannot stream that conversation to PC headphones or inject a voicemail greeting over Wi-Fi. Normal phone ringing stays enabled. Desktop ringtone previews, greeting settings and existing recordings remain available. The [later S26-owned tests](../docs/sharing-return-and-size.md) include a real incoming call and audible desktop ringing. [Android call audio source](https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#VOICE_CALL)

## Replacement radio

The service reads the current adapter's AP capabilities and legally initiating channels at startup. The saved profile is independent of the adapter MAC address. The current driver marks the local 6 GHz channels as unavailable for initiating an AP. A driver advertising a usable 802.11be AP can instead invoke the installed root-owned hostapd helper through the private socket. It explicitly enables EHT, configures WPA3 and required protected management frames, and serves DHCP only on the selected wireless interface. NetworkManager provides the fallback when the replacement driver cannot start an EHT AP. The configured channel plan supports single-link operation up to 80 MHz.

After the swap, the phone dashboard should report **Wi-Fi 7** if the driver, firmware and phone negotiate it. Run the following in Fish from this project to check the actual BSSID, on-link route, peer, negotiated radio and fresh app acknowledgment. If Linux assigns the replacement a different interface name from `wlan0`, the UFW rules must follow that name. The existing helper accepts the new name and can remove rules for the retired name. [NetworkManager wireless settings](https://networkmanager.pages.freedesktop.org/NetworkManager/NetworkManager/nm-settings-nmcli.html) · [Upstream hostapd 2.12 release](https://lists.infradead.org/pipermail/hostap/2026-August/045441.html)

```fish
companionctl status
python3 -B backend/tests/direct_status.py
```

The current UFW allowances cover DHCP from client port 68 and TLS port 41846 on `wlan0` for the direct subnet. The old, single-phone Ethernet allowance from the earlier installation is retained for rollback. The current PhoneBridge listener is bound only to the Wi-Fi interface.

## Rollback

The pre-Wi-Fi source checkpoint is `cec1373`. These commands restore that installation only on a workstation holding the original local rollback files. Run them from the Companion project directory. The Android command reinstalls the saved APK in place, preserving app data. The installer will flag any managed widget file changed since verification.

```fish
systemctl --user stop phonebridge.service
fish backend/wifi/install-eht.fish remove
python3 -B backend/wifi/direct_ap.py restore
fish backend/wifi/firewall.fish remove wlan0
python3 -B backend/install.py --restore verification/direct-wifi/rollback
set -l galaxy (python3 -B tools/galaxy_usb.py)
adb -s "$galaxy" install -r verification/direct-wifi/before/phonebridge-debug.apk
adb -s "$galaxy" shell am start -n dev.localworkbench.phonebridge/.MainActivity
```

The radio removal command disables this user's Wi-Fi 7 socket and deletes its private profile. It leaves the distribution package installed. If the Galaxy does not automatically rejoin its previous network, select that network in Android Wi-Fi settings.
