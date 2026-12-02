# Personal sharing verification

## What ran on the phones

| Check | Result |
| --- | --- |
| NFC contact exchange | The Galaxy S26 Ultra and S24 FE exchanged two different synthetic cards in a physical tap. Each phone received the other card. Neither was added to the system address book. |
| Direct Internet location | The S26 used cellular data and the S24 FE used ordinary Wi-Fi. Both authenticated the saved identity and exchanged encrypted connection details. A synthetic position crossed a direct WebRTC data channel, and the sender received the receiver’s acknowledgment of Stop. Neither handset used a relay candidate. |
| Revocation and expiry | The direct channel carried Stop. Separate clock-controlled tests checked expiry, early revocation and rejection of a late heartbeat that tried to extend a session. No real GPS position was read. |
| Nearby saved-phone pin | With the phones separated, the S24 FE discovered the saved S26 over Bluetooth. The S24 FE owned the transfer group. After accepting, the S26 received the exact test pin over Wi-Fi Direct. No new NFC tap or GPS access was required. |
| Android map sharing | The Android share sheet opened the selected pin in Share. The saved phone accepted the invitation, received the exact synthetic map pin and acknowledged delivery. The test passed without changing location permissions. |
| Independent biometric lock | With global verification off, the S26 required a fingerprint for the contact card. The user verified on the handset and the protected action succeeded. Separate cancellation tests checked that each of the three feature locks blocks the action. |
| Clipboard privacy | The Android controller used a synthetic clipboard for a saved peer. Tests covered initial text, changes in both directions, echo suppression, unknown recipients and loss of focus. The phones’ personal clipboards were left untouched. |

The fixture cards and map pins were cleared from both phones. Location, contact cards, clipboard and their independent locks were returned to their original off settings.

The cross-network tests used the USB harness to forward encrypted invitations and replies. The position and pin travelled between the phones. In normal use, when already apart, you forward the invitation and reply through a messaging app. Network providers can still block a direct route.

## Desktop and release checks

The desktop passed all eight native regression tests. An orderly shutdown test kept the widget connected until the daemon exited. The installed daemon also restarted successfully with the real Quickshell bar subscribed and the bar reconnected. The authenticated clipboard fixture covered default denial, a chosen peer, a two-way session, size limits and revocation. A private Wayland display verified real clipboard events, Unicode and trailing newlines without touching the workstation clipboard. The packaged Quickshell bar displayed a synthetic SIM call, acknowledged its presentation and dispatched Answer and Hang Up from its rendered buttons. No live call was needed.

The S26 passed 22 instrumentation tests and the S24 FE passed four. The two-phone and fingerprint checks above ran separately. The Android unit suite, release builds and lint completed. The two updated release APKs match the certificate of the preceding releases. The source export was compared byte for byte with Git. Both Linux archives passed their internal checksums and a repeated installation into a temporary user profile.

### Live desktop connection after the phone tests

The production bar reconnected to the restarted desktop service. The S26 and PC discovered and selected their saved Wi-Fi Direct identities. NetworkManager timed out before it established the PC-owned group, so the handset could not acknowledge the final desktop call-control probe. The user-approved recovery returned the S26 Bluetooth hands-free transport to idle. Neither pairing was erased, and the regular Wi-Fi settings were left in place. Desktop SIM call popups, controls and live PC clipboard sync require the authenticated phone connection. Their fixture results above do not establish that the handset link is currently online.

## Using the new features

See the [setup guide](../README.md#location-contact-cards-and-clipboard) for permission choices, direct Internet invitations, stopping a location session, contact cards, and clipboard sync.
