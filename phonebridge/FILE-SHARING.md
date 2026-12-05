# PhoneBridge file sharing

[Internet file handoff](INTERNET-FILE-HANDOFF.md) covers the 6 GHz preference, automatic resume when devices move apart, mobile-data controls and the physical Galaxy and Linux verification.

## PhoneBridge Share

Install the **PhoneBridge Share** APK to use the file picker, nearby devices, NFC transfers, biometric approval and transfer history on their own. Its **Devices** screen accepts the desktop widget’s pairing link. With the matching signed Companion installed, launching Share or choosing it in Android’s Sharesheet opens the same sharing engine used by Companion, including its trusted devices, file identity, verification preferences and desktop call group. An existing standalone installation keeps its own private data if Companion is later removed.

**Transfers** shows the actual files, byte progress and payload throughput. The active transfer samples byte counts against a monotonic clock every half second and displays decimal bit/s, kbit/s or Mbit/s as appropriate. Completion shows the average through receiver verification. The last 24 results stay in the serving app’s private storage. The File sharing button in Companion opens this same screen, and its File sharing settings open the approval controls directly.

Build both from the project root using `./gradlew :app:assembleDebug :share:assembleDebug :sharing:testDebugUnitTest`. The two Android apps depend on the same `:sharing` library.

## Open an Android folder on Linux

In **PhoneBridge Share → Share a folder with desktop**, choose a paired desktop and use the Android picker to grant read-only or editing access to one folder. In Companion, **File sharing** opens the same screen. On the PC open **Sharing → Files → Android folder**, choose **Mount folder**, then **Open folder**. This works with either transfer engine. **Stop sharing folder** on the phone revokes the export.

If the PC radio is already connected to ordinary Wi-Fi, the Files view offers **Use PC Wi-Fi for phone**. It joins the selected phone’s private Wi-Fi Direct group for this session. Unmount the folder or choose **Restore PC Wi-Fi** to return to your previous network. Ethernet can stay connected throughout. If UFW is active, this phone-owned connection needs TCP 41846 from 192.168.49.1 to 192.168.49.250 on the chosen wireless interface.

The Files view shows the native Linux path. **Open in…** lists installed file managers among Dolphin, Thunar and Yazi. Yazi opens in a terminal. Shell commands can use the same path. The mount uses the paired Wi-Fi Direct connection, reads requested file ranges and writes changes back to the Android document provider. The read cache defaults to 16 MiB and can be disabled or resized in Files. Cached blocks are validated with the phone before reuse. If the link drops, reconnecting the same phone restores the directory. Reopen files that were already open during the disconnect. Provider support determines which edits and seeks are available.

For shell use, run `companionctl files.mount.start` and read the returned `path`. `companionctl files.mount.status` reports the current mount. `companionctl files.mount.stop` unmounts it. Linux needs FUSE 3, a usable `/dev/fuse` and a user systemd session.

The Galaxy S26 Ultra and the PC’s FastConnect 7800 passed the physical mount test over the phone’s 5 GHz Wi-Fi Direct group. The desktop read selected ranges, copied a 256 KiB file, edited it in place and moved it across folders. The same mount recovered after the radio link was interrupted. The Galaxy verified the edit, then revoked the folder. Linux unmounted it and restored the PC’s previous Wi-Fi connection. Ethernet stayed connected throughout.

To repeat with generated files, install the Companion debug and Android test APKs on the paired Galaxy. From `phonebridge/`, run `python3 -B tools/verify_desktop_mount.py --use-pc-wifi --check-reconnect`. USB carries the test controls. The mounted file data crosses Wi-Fi Direct.

## Enhanced file transfers

**Classic** is the default on existing installations and new devices. To use **Enhanced**, select it in **Settings → File transfer engine** on the PC and **Share → Settings → File transfer engine** on each participating phone. The PC also has this switch under **Sharing → Files**. Pair each phone with the desktop in **Devices**. Older pairings may need one Wi-Fi Direct reconnection to exchange the file-sharing key.

| Connection | Setup |
| --- | --- |
| Wi-Fi Direct | Connect the paired phone to the PC over Wi-Fi Direct. The app selects this group automatically, including when a wired address was saved earlier. |
| Ethernet | Connect the phone’s Ethernet interface and enter the PC’s on-link wired address in **Sharing settings**. |
| USB cable | Connect a data-capable cable. In the desktop Files panel, choose **Connect USB cable** and select the phone. In the phone’s Sharing settings choose **Connect USB cable** and approve Android’s accessory prompt. Linux needs libusb and permission to open the selected USB device. USB debugging is unnecessary. |
| USB tethering/IP | Enable USB tethering in Android. Find the IPv4 address assigned to the PC’s USB network interface in **Sharing → Files** and save that address on the phone. |

The desktop listens on TCP port `43892` while Enhanced is selected. If a desktop firewall filters inbound connections, allow the participating phones on the chosen LAN or tether interface. The phone verifies the paired desktop’s TLS certificate and the desktop authenticates each phone. Android’s send and receive verification preferences apply to interactive transfers.

- **Send from Android.** Pick documents, share from another app or drop documents onto the open Share activity. Under **Choose a receiver**, select the desktop. Android reads each source to calculate its SHA-256, then reopens it to stream the contents. A batch transfers up to four files at a time without making full outgoing cache copies. Keep the source documents available until delivery completes.
- **Send from the desktop.** Open Share on the phone. In **Sharing → Files** on the PC, select the receiving phone and drop files on **Drop files to send**, or choose **Choose files…**. On Android, open **Receive files** and select **Accept files**.
- **Send through the desktop.** Select the same paired desktop on both phones and open Share on both. On the sender, choose the phone listed as **Via** that desktop. The desktop holds a private temporary copy while the recipient accepts and verifies the files. The sender sees completion after the recipient confirms saving them.
- **Sync a folder.** Choose **Continuous folder sync → Choose folder to sync** on Android and grant access to one folder. The phone checks the folder and its subfolders every 30 seconds after each scan. It sends new or modified files into the PC’s Downloads folder under `PhoneBridge Sync/<phone ID>/<folder ID>/`, preserving relative paths. Removing a source file keeps the desktop copy. The foreground notification shows sync status. **Stop folder sync** ends the subscription, as does switching the phone to Classic.

## Send and receive

On first launch, give each phone a sharing name. You can rename it later under **File sharing → Sharing profile**. An unfamiliar phone cannot discover your PhoneBridge name through a nearby-device search.

- On Android, choose **Share → PhoneBridge** in a sending app or use **File sharing → Choose files**. A shared text selection is delivered as a text file.
- For a first phone-to-phone transfer, unlock both phones, leave the receiver on the PhoneBridge home or File sharing screen, and hold their NFC antennas together briefly. After the handoff the phones can be separated. By default, file data travels over the sending phone’s Wi-Fi Direct group. The optional Bluetooth mode also supports an NFC introduction.
- To send to a saved phone without tapping, choose **Always** on both phones at their first NFC introduction. Next time, pick your files, open **Choose a receiver**, and select the phone marked **Nearby · Bluetooth**. NFC also works for later transfers.
- To send from the PC, open the top-bar phone/battery widget and choose **Sharing → Files → Choose files…**. Files go to the authenticated phone shown in the panel. You can cancel an outgoing transfer before the files are committed. Both directions show bytes transferred and speed in bits per second. **Open folder** opens the PC’s received files.
- To send to the PC, select its name on the phone. Selecting a saved desktop asks Companion to reconnect even if Bluetooth discovery has no result. Once connected, the PC pulls from the phone’s file server on its existing Wi-Fi Direct group. This also works with cellular calling disabled.

## Large selections

The default is **256 files per transfer**. On a phone, open **Share → Settings → Files per transfer**. On a PC, open the bar’s **Sharing → Files → Files per transfer**. Both settings accept a whole number from **1 through 2,048** and apply to sending and receiving. The lower of the two devices’ limits applies. For example, set both devices to 1,500 to send 1,001 photos in one selection. The **1 TiB** combined limit (1,099,511,627,776 bytes) applies to both phone-to-phone transports, paired desktop transfers in either direction and internet continuation. A single file may use the whole limit. Classic needs Android storage to stage outgoing data. Enhanced reads outgoing documents directly. Both engines need space on the receiving device for the delivered files. An older endpoint can still enforce its earlier 64 GiB limit.

If a saved Galaxy stays on **Connecting** before a batch starts, open **Settings → Connections → Wi-Fi → ⋮ → Wi-Fi Direct** on the phone and select the PC while the desktop is connecting to the saved phone. Samsung may display a hardware address. On the PC, `iw dev` shows the matching address next to `type P2P-device`. After the connection forms, return to Share. Pairing keys and saved networks can stay in place. The [hardware audit](../docs/sharing-batch-audit.md) records the verified roles and transfers.

Update the sharing engine on both devices for selections over 32. On a phone with both apps, update Companion as well as Share. On the PC, update both the daemon and the panel. Earlier releases accept up to 32 files at once. Some Android apps also impose their own selection or share-intent size limits. Use **Send files** in PhoneBridge when another app cannot open a large selection.

If the desktop shows a 70-second timeout that mentions `zenity --list`, the older desktop helper timed out while waiting for you to choose a phone. An updated chooser waits until you select a phone or cancel it. A PC already shown as connected in Share can receive files immediately. For a transfer between phones, open **Receive files** on the receiving phone to give that transfer priority over desktop reconnection.

## Receive while Share is closed

Update both phones. On the receiver, open the gear in **PhoneBridge Share** or the **Share** screen in Companion. Under **Background receiving**, turn on **Receive from saved phones** and allow **Nearby devices** and **Notifications**. This option starts off, including on upgrades. Only phones previously saved by choosing **Always** can deliver unattended. Background discovery on its own does not authorize file delivery. An Android force-stop or disabling the needed notification channel makes the receiver unavailable.

Choose **Verify each background transfer** to require a strong biometric just for this feature. **Verify before receiving** also applies if it is enabled. Tap the approval notification to show the system biometric sheet. Verification never opens the Share home screen. Until it succeeds, the sender waits and no download is created. Cancelling or letting the prompt expire rejects the transfer. Without a biometric requirement, an authorized transfer starts automatically. The live notification shows progress and speed, lets you cancel and reports completion. Finished files appear in **Downloads/PhoneBridge**.

### Keep using Wi-Fi while files transfer

Under **Phone-to-phone transport** select the behavior you want.

| Setting | What happens |
| --- | --- |
| **Wi-Fi Direct by default** | The usual fast transfer. The sending phone owns the Wi-Fi Direct group. |
| **Bluetooth for background transfers** | File data travels over Bluetooth when the receiving phone has left Share. A foreground transfer still uses Wi-Fi Direct unless the other phone has requested Bluetooth for all transfers. |
| **Bluetooth for all phone transfers** | File data travels directly over Bluetooth for saved phones and compatible NFC taps. The phones do not need a router, internet access or Android Bluetooth pairing. |

Either phone can request Bluetooth. Both must run a compatible release and grant Nearby devices access. If that path is unavailable, a transfer that requires Bluetooth stops. It never silently switches to Wi-Fi Direct. This choice leaves desktop transfers, calls, location, contact cards and clipboard behavior unchanged.

## Find saved devices with Bluetooth

Open the gear in **PhoneBridge Share → Sharing settings → Find saved devices with Bluetooth**. Each phone has its own setting.

| Setting | When saved devices can find the phone |
| --- | --- |
| Off | Use NFC, a connected desktop, or the existing foreground Wi-Fi Direct search. |
| While Share is open | The phone is available on Share’s Home, Devices, Transfers and Receive screens. This is the default. |
| Also in the background | Saved devices can find the phone after you leave Share. Android shows an ongoing discovery notification. |

Allow **Nearby devices** when prompted. On the PC, open **Sharing → Devices** in the desktop popup. Turn on discovery under **Saved phones nearby**. You can also change the PC’s sharing name here. A previously paired PC and phone need to reconnect once over Wi-Fi Direct after updating to exchange their discovery key. The PC can then find the phone and offer **Connect**. Share recognizes devices saved in PhoneBridge through an NFC introduction or the desktop widget’s pairing invitation.

Bluetooth broadcasts rotating, pair-specific presence proofs. For updated phones, a short authenticated Bluetooth connection can negotiate the transfer and wait for approval. Wi-Fi Direct is the default for file contents. The Bluetooth file option uses the same direct Bluetooth connection for the contents and does not create, join or remove a Wi-Fi group.

Wi-Fi Direct transfers use pinned TLS. The optional phone-to-phone Bluetooth transport authenticates the saved devices and encrypts each record with AES-GCM. Both transports verify file contents with SHA-256. The sender reports completion after the receiver confirms that it has saved the files.

## Resume, duplicates and receiving folders

Update both devices for resumable transfers. If a transfer stops, open **Transfers**, select the stopped outgoing transfer, then choose **Resume transfer** and the same receiver. If Android has cleared the temporary selection, pick the original file again. The receiver requests the missing bytes and verifies the entire file before making it available. A full file with a different name can still be a duplicate. Two files with the same name and different contents are both kept.

**Skip identical files already received** is on by default under **Share → Settings**. Share rechecks the saved file's SHA-256 before skipping it. If you have edited or deleted your copy, Share can receive the original again. Turn this setting off if you want distinct copies. An unfinished Android transfer stays pending in **Downloads/PhoneBridge**. Android can eventually expire pending files. Retry before clearing the app's data or cleaning storage.

| Type | Default Android folder |
| --- | --- |
| Photos and camera images | DCIM |
| PDF, text, spreadsheets, presentations and OpenDocument files | Documents |
| Video | Movies |
| Audio | Music |
| Other extensions or no extension | Downloads |

Open **Share → Settings → Receiving folders**, enter an extension and choose a destination. **Choose another folder** opens Android's folder picker. Android may require you to grant access to unusual file type and folder combinations. **Reset** beside a rule restores its default. Rules apply to future receipts and leave existing files where they are.

On Linux, current peers use your XDG Pictures, Documents, Videos, Music and Downloads folders. To override a desktop extension, create `~/.config/phonebridge/receiving-folders.json`. Use lowercase extensions without a dot and absolute folder paths. For example, `{"csv":"/home/yourname/Documents/Reports"}` sends CSV files to Reports. The next transfer reads the new rules. Unfinished desktop transfers remain under Downloads/PhoneBridge.

## Pair two phones without NFC

Open **Share → Devices → Pair a phone with QR** on both phones. On the first phone choose **Show my code**. On the second choose **Scan a phone**, check the name and show the reply. Scan the reply on the first phone, confirm the second phone's name and have the second phone scan the final confirmation. Each code exchange expires after five minutes. The camera is used only when you choose to scan. Once saved, the phones use the same discovery, biometric preferences and transfer settings as an NFC pair.

With both debug APKs for Companion installed on the selected USB Galaxy and the desktop paired, run `python3 -B backend/tests/direct_files.py`. The test generates a unique file, checks both copies, and checks that the same desktop call session and group remained connected throughout. Pass `--during-call` to start the round trip after answering a real SIM call and verify that the same call stays active in both directions. If a direction uses biometric approval, approve it on the phone as usual.

For the two-phone hardware check, install the current debug apps and their instrumentation APKs. Run `python3 -B tools/verify_background_files.py --receiver s26` with both saved phones unlocked and on USB. Add `--biometric` for a witnessed fingerprint check or `--wifi-direct` to exercise the default route. The fixture uses a generated file, compares SHA-256 on both ends and restores the original feature settings. It does not remove another app’s Wi-Fi Direct group.

## Samsung biometric verification

Open **PhoneBridge → Settings → File sharing** or open **File sharing** directly from the dashboard. The global send and receive controls are saved independently. A third switch under **Background receiving** can require verification only when Share is closed.

| Control | When the system asks |
| --- | --- |
| Verify before sending | Before the phone serves file data. Choosing a saved phone, tapping by NFC and sending to the paired PC all use this check. |
| Verify before receiving | Before the phone accepts the file contents or creates download entries. A PC sender waits for approval before sending its first chunk. |

Both switches default to off. Changing either switch requires an enrolled strong biometric on that phone. On supported Galaxy models the system presents Samsung’s native fingerprint prompt. Each approval signs a fresh challenge for one batch in Android Keystore. It cannot authorize the next transfer. Cancellation, lockout, missing enrollment and a verification timeout block the protected direction. The sender can retry a file selection. The app can show a silent request to open PhoneBridge for a protected incoming desktop transfer when Android notification access is enabled. Otherwise, open the app while the request is pending.

## Remember a person

The save prompt is independent of delivery. Each phone chooses its own preference. PhoneBridge stores these identities in its private DataStore.

| Choice | Effect |
| --- | --- |
| Always | Saves this peer across restarts. |
| Only this time | Keeps this exchange temporary. The next NFC introduction offers the choice again. |
| Never | Suppresses future save prompts for this peer. An intentional NFC tap can still transfer a file. |
| Don’t show again | Suppresses all future save prompts on this phone. |

**Forget** removes a saved peer. **Reset contact prompts** enables the suppressed save prompts again. Nearby advertising uses temporary cryptographic proofs. File transfers use one-time group credentials and a transfer token. A USB cable is needed only for development and inspection.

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

## Repeat the two-phone checks

Use two unlocked, USB-connected phones that already know each other. Install the matching debug and Android test APKs for the app that owns sharing on each phone. In the example below, Companion owns sharing on the sender and standalone Share owns it on the receiver. Replace the two placeholder serials with values from `adb devices -l`. No GPS samples, contacts or clipboard contents are needed.

```sh
python3 -B tools/verify_personal_peers.py SENDER_SERIAL RECEIVER_SERIAL --test location --offer-network cellular --answer-network wifi
python3 -B tools/verify_personal_peers.py SENDER_SERIAL RECEIVER_SERIAL --test pin
```

The test forwards public identities and encrypted connection messages over USB. Location and pin data cross the peer connection. The location check confirms the negotiated network types and receipt of Stop. The pin check opens an Android share intent and exercises consent, the foreground service and the receipt displayed by Share.

## Local verification and rollback

From the repository root in Fish, run the following build and local tests. The desktop integrity tests include collisions, empty files, checksum failures and interrupted streams.

```fish
source tools/40-android-development.fish
./gradlew --offline :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug
cmake --build backend/build --parallel 8
ctest --test-dir backend/build --output-on-failure --parallel 3
adb devices -l
```

Select the USB serial for each physical Galaxy. Install the two APKs, run the automated handset suite and reopen PhoneBridge.

```fish
adb -s "$serial" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$serial" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$serial" shell am instrument -w -r dev.localworkbench.phonebridge.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$serial" shell am start -n dev.localworkbench.phonebridge/.MainActivity
```

The test-only APK contains an external content provider and sending activity for generated files. For an NFC or saved-device check, open the receiver’s home screen and run the fixture on the sender. Use a fresh fixture label for each run. Compare the SHA-256 of the test app’s source with the copy in the receiver’s Download/PhoneBridge directory. The physical fingerprint scenarios also require a real enrolled finger and a paired workstation.

```fish
adb -s "$sender" shell am start -n dev.localworkbench.phonebridge.test/dev.localworkbench.phonebridge.fixture.ShareFixtureActivity --es label Example01 --ez multiple true --ez chooser true
adb -s "$sender" shell run-as dev.localworkbench.phonebridge.test sha256sum cache/PB-fixture-Example01.bin
adb -s "$receiver" shell sha256sum /sdcard/Download/PB-fixture-Example01.bin
```

The pre-sharing Android source checkpoint is `92679d4`. Its signed APK and the desktop rollback archive are under `verification/file-sharing`. The desktop restore command checks the installed files before applying the snapshot.

```fish
python3 -B backend/install.py --restore verification/file-sharing/rollback
adb -s "$serial" install -r verification/file-sharing/before/s26-phonebridge-debug.apk
```

For a workstation running the dedicated hostapd Wi-Fi 7 service, the checked-in helper supports lending the radio to a sending phone and taking it back. Refresh an older installation with `fish backend/wifi/install-eht.fish install`. The Wi-Fi 7 hardware and channel depend on the adapter, driver and local regulatory domain.

To restore the previous system helper on this workstation, run the following from the project directory.

```fish
sudo install -o root -g root -m 0644 verification/file-sharing/before/wifi7/eht_ap.py verification/file-sharing/before/wifi7/direct_ap.py /usr/local/lib/phonebridge-eht/
```

## Scheduled transfers

Open **Transfer queue** in Share, pick a saved device, then choose **When ready**, **At a time** or **Overnight**. You can also schedule the current selection from the receiver screen. On the desktop, open **Sharing → Queue**. Each sender delivers one batch at a time. Higher priorities run first among eligible batches, with the oldest batch first at the same priority. You can edit a pending batch or cancel it.

**Transfer policies** on the phone controls the minimum battery level, the batch size that requires charging, the storage reserve, thermal pausing and metered connections. Zero disables a numeric threshold. **Queue regular sends to saved devices** applies the queue to the ordinary phone sender. Enhanced mode can prefer a configured, reachable Ethernet or USB tether address over Wi-Fi Direct. A connected USB accessory already takes precedence. The phone’s metered-data consent still applies when queued transfers are allowed to use metered data.

The overnight window defaults to 22:00–07:00 in the phone’s local time. The sender can resume an eligible batch after charging starts, the phone cools, or a saved device returns. Android can delay background work during Doze. A scheduled time is the earliest permitted start. The receiving phone’s approval and background-discovery settings still apply.

Android saves an app-private copy of queued files. The desktop keeps references to the selected local files and checks their identities before sending. An interrupted batch with uncertain delivery stays in the queue for review. Confirm the receiver’s copy before choosing **Retry**. Classic transfers reuse verified partial data where supported. Enhanced transfers can restart the affected batch.
