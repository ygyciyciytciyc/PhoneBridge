# PhoneBridge 1.5 developer preview

For desktop SIM calls, install Phone 1.2 and Companion 1.5 on the handset and the Linux x86-64 package on the PC. Share 1.4 can also run by itself on a second phone. All three apps require Android 15 or newer. The desktop package targets CachyOS or Arch Linux with Hyprland.

Start a file transfer nearby and it can resume over a direct encrypted internet connection when the devices move apart. Both ends must allow the handoff. On Linux, install `libdatachannel` for this feature. This preview also includes QR pairing, resumable transfers and opt-in background receiving on Android.

The three APKs are release builds signed with the same **Android development certificate**. Its SHA-256 fingerprint is `c9b6d4c8f9de816c5446a1174a0564c7ed4ef7bed239c14d02f23a3b7fe086d7`. Moving to an unrelated production key will require uninstalling these preview apps and will remove their local data.

Companion and Share include WebRTC. The tagged source includes the notices in `phonebridge/third-party/webrtc/`. See the upstream [license](https://github.com/webrtc-sdk/webrtc/blob/bcc1cac333/LICENSE) and [patent grant](https://github.com/webrtc-sdk/webrtc/blob/bcc1cac333/PATENTS). QR pairing uses ZXing Core and ZXing Android Embedded. Their licenses and notices are in `phonebridge/third-party/zxing/`.

## SHA-256 checksums

```text
6f3b7dbf6f5ee903ec691cc9f692e7b72292ff0266131c72d47ecb6e4555d6a3  PhoneBridge-Companion.apk
befe27e1db0e42ce56670fbc110a357f64379125ce9817cf3e495b2851fbb35e  PhoneBridge-Desktop-linux-x86_64.tar.gz
32972fc5304316b5f461e57dcb1258315d34071a75adfbbaa6862b6ae33da63c  PhoneBridge-Phone.apk
a9d598057b9e84e0864052c0dbb286ee4b57a16efef65bed8024c84d0b362bf0  PhoneBridge-Share.apk
```
