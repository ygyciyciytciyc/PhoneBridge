# PhoneBridge sharing verification, 2–3 December 2026

## One transfer can total 1 TiB

Phone-to-phone Wi-Fi Direct, Bluetooth, desktop sends and receives, and internet continuation all use a combined ceiling of 1,099,511,627,776 bytes. A single file may occupy the entire allowance. The configurable count remains 1 through 2,048, with a default of 256. Updating both ends is necessary for the new byte ceiling. Free space, Android staging, time and the underlying filesystem still constrain real transfers.

On the physical Galaxy S24 FE and S26 Ultra, `TransferSizeDeviceTest` decoded transfer metadata and resume offsets for one file at the limit and a two-file batch summing to the limit. Both phones rejected a file or batch one byte over. On CachyOS the daemon accepted an exactly 1 TiB sparse file, rejected a larger file and rejected a larger combined batch. The Python receiver checked the same boundaries before accepting payload data. No test wrote or transmitted a terabyte.

## Android visual verification

The shared Compose UI used by Companion and standalone Share now has a graphite background, blue radar and actions, outlined device cards, dated transfer history and a sheet for file selection. The screens retain the existing file picker, recipient flow, verification and privacy settings. The mockup’s example devices and transfers are never inserted into production history. The optional `ShareAppearanceTest` captures Home, Transfers, Devices, Sharing settings, Clipboard and Send files. Its synthetic receipts live only in memory. All six S26 screenshots were captured and visually checked.

## S26-owned desktop connection

The desktop chooser previously reported a Python timeout after the Zenity list had been open for 70 seconds. Selection now waits for the user and treats dismissal as cancellation. The radio logs showed a separate problem on return. The Galaxy attempted to rejoin a previously saved phone-owned group, while the desktop configuration expected to own it. The PC-owned retry formed a group, but NetworkManager retired it about five seconds later when the selected peer had not joined. That behavior matches the [NetworkManager Wi-Fi Direct peer check](https://github.com/NetworkManager/NetworkManager/blob/1.58.0/src/core/devices/wifi/nm-device-wifi-p2p.c). The Samsung group was created through Android’s [public Wi-Fi Direct group configuration](https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pConfig.Builder). No saved phone networks or existing trust records were erased.

First, a physical trial moved the regular PC Wi-Fi to an S26-owned group, transferred the same 60 bytes both ways through pinned TLS, and restored the original Wi-Fi profile and Ethernet route. The installed setup now uses the separate `pb-share0` station. It keeps both normal PC network interfaces up throughout. With the phone in the background, the desktop acknowledged a fresh status request on `192.168.49.250%pb-share0:41846`, and the Galaxy was the group owner at `192.168.49.1`.

Two unattended tests removed the dedicated PC connection for 50 and 120 seconds. From restarting the desktop companion to verified reconnection, the measured times were 79.1 and 31.0 seconds. Both delivered a unique file whose checksum was verified on the Galaxy. The regular PC Wi-Fi profile and Ethernet default route were unchanged. A subsequently observed minute-long TLS retry interval was capped at five seconds while the phone owns the group. These are simulated departures and returns with physical radios. They do not establish that a powered-off phone, disabled background discovery or every future OS update will behave identically.

The S24 FE also sent 1,001 distinct files over Wi-Fi Direct to the S26. Both phones verified the same batch digest, `95f522eb3b746023dc527f5e308d5e5685f3a6a5bb8cd6378c99d9d774fe806b`. On the S26-owned desktop link the real widget received a carrier incoming-call event and presentation request, followed by the call ending. A separate physical test sent an incremental synthetic contact, notification and incoming-call event, checked acknowledgments, and deleted the test rows. It never placed or answered a cellular call. Bluetooth HFP voice routing remains unchanged.

A separate batch of 1,001 files went from CachyOS to the S26 and back over the same phone-owned group. The S26 reopened each file and checked its contents. Both devices verified the same SHA-256 digest, `d1918d746386bed6554610e17f5719f797e3aab19b42d0026aab1c427aa262d6`. The test restored the original limits and removed its generated files.

## Incoming ringtone on the PC

The local Pear excerpt played in preview, in a simulated incoming call and on a real carrier call through the Technics EAH-AZ100. On the real call the user had reconnected the standalone microphone. The desktop started the Pear alert 0.09 seconds after requesting it. The isolated ringtone stream contained 72,800 measured samples. No microphone or conversation was recorded. Incoming alerts now use a separate event stream and retain the user's chosen ringtone, output, fade and volume.

With the calling S24 FE and receiving S26 Ultra both connected to CachyOS for Bluetooth calls, the desktop had a separate S24 playback stream going to the Technics. The user heard the S26's Pear ringtone together with a repeating beep. Disconnecting Bluetooth on the S24 removed the beep. A missing microphone and that second phone route can each affect a real-call test even when the preview sounds right.

## Two phones connected to the same PC

During an eligible desktop cellular call, Companion identifies the selected handset from its existing Bluetooth binding. The installed [WirePlumber linking policy](https://pipewire.pages.freedesktop.org/wireplumber/policies/linking.html) then suspends other handsets' hands-free playback and microphone links. Existing links keep their original target and volume. New streams wait until the call ends. The selection expires automatically if the Companion process or its authenticated connection goes away.

The private two-phone test passed eight consecutive runs. It checks both directions for each handset, a third stream arriving during ringing, normal release, sudden service termination and reversing the selected phone. A separate media stream, headset, meeting stream and desktop ringtone remained connected throughout. All 15 native desktop tests passed. The installed files matched their tested sources and the installer verified its rollback manifest.

On 3 December the S24 placed another real call to the S26 with both paired to CachyOS. The S24 initially had both a microphone route and a playback route to the Technics. Within 0.43 seconds of the desktop receiving the S26 incoming event, the route observer saw both S24 streams disconnected from PC audio and the Pear alert connected to the Technics. The S26, S24 and Technics were all present during the call. The listener confirmed hearing only the custom Pear ringtone. At hang-up the desktop released the reservation. The observer used audio routing metadata only.

The listener subsequently reported that in-call audio was working again. The cause of the earlier silence remains unconfirmed.

## Return with a stopped Bluetooth scan on 3 December

After an actual absence, CachyOS still had its original running backend and attached widget. Its Bluetooth scanner recognized the saved Galaxy. The S26's Companion and discovery services were running and advertising, but Android reported one scan start and one stop, marked the registration as forced, and had no Wi-Fi Direct group. The clocks agreed and the phone still had the correct saved group and channel. A desktop reconnect request reached the dedicated station helper, which timed out waiting for the phone to host its group.

Restarting only the S26 Companion restored the authenticated link in 27.1 seconds with the same desktop process, trust and regular Wi-Fi. Android documents [onScanFailed](https://developer.android.com/reference/android/bluetooth/le/ScanCallback#onScanFailed(int)) as a failure to start a scan. The app was waiting for that callback or for the scanner to become unavailable, so it could miss the end of an already running registration.

Companion 1.8.1 and Share 1.7.1 renew a filtered scan after 60 seconds without a recognized advertisement, using their existing retry delay and discovery settings. The clock includes time spent asleep. With discovery off, the app leaves the scan off. Only a verified advertisement from a saved device resets the timer.

The opt-in `DesktopScanRecoveryTest` leaves the S26 dashboard in the background and stops only Companion's own scan registration. The app rediscovered the PC in 68 seconds. On a second run the test also removed the authenticated PhoneBridge Wi-Fi group and confirmed that the link went down. Within 117 seconds the S26 had recreated its group, recognized CachyOS again and authenticated. The desktop backend kept the same process ID, regular Wi-Fi profile and default routes through both tests. Neither device needed a Settings visit or a new pairing.

After recovery, a generated 44-byte file went from CachyOS to the S26 and back over the phone-owned group. Both ends verified SHA-256 `6ebbea941b64b84e6e46fa6b0a420bfef79347741d6b32d36ecfc0f4359fa371`. The phone acknowledged a fresh desktop status request and the Bluetooth hands-free profile was connected.
