# PhoneBridge developer preview

For desktop SIM calls, install Phone 1.2 and Companion 1.2 on the handset and the Linux x86-64 package on the PC. Share 1.1 can also run by itself on a second phone. All three apps require Android 15 or newer. The desktop package targets CachyOS or Arch Linux with Hyprland.

The three APKs are release builds signed with the same **Android development certificate**. Its SHA-256 fingerprint is `c9b6d4c8f9de816c5446a1174a0564c7ed4ef7bed239c14d02f23a3b7fe086d7`. Moving to an unrelated production key will require uninstalling these preview apps and will remove their local data.

Companion and Share include WebRTC. The tagged source includes the notices in `phonebridge/third-party/webrtc/`. See the upstream [license](https://github.com/webrtc-sdk/webrtc/blob/bcc1cac333/LICENSE) and [patent grant](https://github.com/webrtc-sdk/webrtc/blob/bcc1cac333/PATENTS).

## SHA-256 checksums

```text
7d4c2a6e58a41564f2e9cf3fdbfa150dc69c7328b1f70cb11150d343b46124a3  PhoneBridge-Companion.apk
bca73e80195f739eb9a3641773ce26f47579f605070eaf560b018ee3b9eb8afb  PhoneBridge-Desktop-linux-x86_64.tar.gz
32972fc5304316b5f461e57dcb1258315d34071a75adfbbaa6862b6ae33da63c  PhoneBridge-Phone.apk
f3715eba96aa4c1a6dc1f6efe3274b33e7520bbedd8202ca1ab39a5962a8f9f5  PhoneBridge-Share.apk
```
