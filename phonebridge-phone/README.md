# PhoneBridge Phone

PhoneBridge Phone is an independent Android dialer. Install it and choose **Settings → Apps → Choose default apps → Phone app → PhoneBridge Phone** on the Galaxy. Android delivers incoming and ongoing calls to its `InCallService`. The Phone app can start with just a SIM and uses the same Android contacts provider as Samsung Contacts. Keypad, Recents, Contacts, Favorites and the in-call screen are all local.

The keypad opens in AMOLED black with round keys and a green call button. Open **Keypad → ⋮ → Dialer appearance** to choose a keypad, a text field, or both. You can change the key shape, size, letters and accent color. Backgrounds include the app theme, an animated aurora, your current Android wallpaper, a photo or GIF, and a muted looping video. Background dimming adjusts contrast. Existing explicit app-theme selections carry over on upgrade.

Incoming and active calls follow the dialer’s appearance. Open **Settings → Call appearance → Call screen style** to preview either screen. Turn off **Match dialer appearance** to give calls their own controls, colors, keypad and background. A previously selected call photo or video carries over as a separate call style. Carrier video uses its live video surface. During a call, tap a keypad digit to send it immediately, or use the optional text field and tap **Send tones**. Closing the keypad cancels the unsent digits. The previews use a fictional caller and can be tried without a SIM call.

## Optional CachyOS integration

Install the matching signed PhoneBridge Companion APK on the same handset. In **Companion → Settings → Connection**, select a trusted desktop. Enable **Desktop Mode** and **Settings → Calls → Cellular calls** in Companion. That page shows **PhoneBridge Phone · Connected** once Companion has authenticated the PC and bound the local dialer. Existing Companion users keep their pairing. Desktop pairing, direct Wi-Fi, file sharing, sync and carrier-video sharing preferences all live in Companion.

The desktop talks to Companion over pinned TLS on Wi-Fi Direct. The PC hosts first-time pairing. A saved phone can host later connections when its desktop profile has the dedicated Wi-Fi station enabled. Companion talks to Phone through an explicitly addressed Android bound service protected by a signature permission. Each side checks the caller’s UID, package, signature, protocol version and session. The dialer publishes real Telecom changes and exposes the controls available for each call. If the desktop or Companion goes away during a call, Android and the Phone in-call controls retain the call. A returning Companion gets the current snapshot.

## Phone features and platform limits

| Area | Behavior |
| --- | --- |
| Dialing and contacts | T9 and partial-number search, speed dial, SIM selection, contact photos, favorites and the system contact editor use the current handset data. Opening the keypad offers the last outgoing number for redial. The first new digit replaces it. An explicit `tel:` link opens with its own number. Call history includes filters, grouped calls and user-selected backup and restore. |
| In-call controls | Answer, decline, silence, DTMF, mute, audio routes, call waiting, holding, conference and RTT follow the capabilities Android Telecom supplies. The system handles emergency routing. The phone keeps its locked display asleep while the awake desktop confirms the ringing call is visible, and returns to local alerting if the desktop drops out. |
| Carrier video | Enable **Carrier video** in Companion and choose **Show incoming video on CachyOS** for an eligible active video call. The phone gives the carrier a dedicated receiving surface, so it can forward incoming frames while its screen is off. Desktop video actions request receive-only video and leave the handset camera closed. Sending a PC camera requires a camera ID the SIM video provider can actually open. |
| Audio and voicemail | Android Telecom supplies the handset, speaker, wired and Bluetooth call endpoints. A paired desktop can act as a hands-free headset for SIM calls. Companion supplies the enabled PC endpoint name over its signed local connection. The desktop can request that specific endpoint over Wi-Fi Direct when it is available. Carrier voicemail depends on the subscription. Raw call audio over Wi-Fi and voicemail greeting injection require privileged access. |
| Samsung and carrier features | Local spam and business labels can be imported. Carrier forwarding, barring, Wi-Fi Calling and other network settings depend on the SIM and firmware. Samsung Smart Call’s private database and Samsung’s local Direct Voicemail service require OEM access. Recording uses two-way cellular audio only when Android actually grants it. |

Android documents the role of the default phone app and the video surfaces exposed by Telecom. [Default phone application](https://developer.android.com/develop/connectivity/telecom/dialer-app) · [InCallService.VideoCall](https://developer.android.com/reference/android/telecom/InCallService.VideoCall) · [Signature permissions](https://developer.android.com/guide/topics/manifest/permission-element#plevel) · [Android AudioManager source](https://android.googlesource.com/platform/frameworks/base/+/ab286e477aec81902c1661a80661eee0e50713c8/media/java/android/media/AudioManager.java)

## Local development and verification

Use the checked-in Gradle 9.4.1 wrapper, JDK 17, AGP 9.2.1, Kotlin 2.4.21 and Compose BOM 2026.09.00 on CachyOS. The project targets Android 17 / API 37 and supports API 35 and later. The following Fish commands build both debug APKs for this project and exercise its standalone UI on the physical Galaxy. `ACTION_DIAL` below opens an editable, fictional number.

```fish
source ../phonebridge/tools/40-android-development.fish
set -l galaxy (python3 -B ../phonebridge/tools/galaxy_usb.py)
./gradlew --offline :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug
adb -s "$galaxy" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$galaxy" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$galaxy" shell am instrument -w dev.localworkbench.phone.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$galaxy" shell cmd role get-role-holders android.app.role.DIALER
adb -s "$galaxy" shell am start -W -a android.intent.action.DIAL -d tel:+12025550183 -n dev.localworkbench.phone/.MainActivity
mkdir -p verification
android screen capture --device="$galaxy" -o verification/keypad.png
```

With the matching Companion and desktop installed, `companionctl device.dialer.probe` checks the entire PC → Companion → dialer → PC path using a read-only request. The Companion instrumentation argument `-e pairedDialer true` also exercises a stale call ID. The [Companion project](../phonebridge/README.md) contains the direct Wi-Fi, native backend and rollback workflows.
