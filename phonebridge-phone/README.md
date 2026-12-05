# PhoneBridge Phone

PhoneBridge Phone is an independent Android dialer. Install it and choose **Settings → Apps → Choose default apps → Phone app → PhoneBridge Phone** on the Galaxy. Android delivers incoming and ongoing calls to its `InCallService`. The Phone app can start with just a SIM and uses the same Android contacts provider as Samsung Contacts. Keypad, Recents, Contacts, Favorites and the in-call screen are all local.

The keypad opens in AMOLED black with round keys and a green call button. Open **Keypad → ⋮ → Dialer appearance** to choose a keypad, a text field, or both. You can change the key shape, size, letters and accent color. Backgrounds include the app theme, an animated aurora, your current Android wallpaper, a photo or GIF, and a muted looping video. Background dimming adjusts contrast. Existing explicit app-theme selections carry over on upgrade.

Incoming and active calls follow the dialer’s appearance. Open **Settings → Call appearance → Call screen style** to preview either screen. Turn off **Match dialer appearance** to give calls their own controls, colors, keypad and background. A previously selected call photo or video carries over as a separate call style. Carrier video uses its live video surface. During a call, tap a keypad digit to send it immediately, or use the optional text field and tap **Send tones**. Closing the keypad cancels the unsent digits. The previews use a fictional caller and can be tried without a SIM call.

## Programmable DTMF profiles

Open **Settings → DTMF profiles** to create a sequence or customize the **Phone menu**, **Voicemail** or **Conference code** template. Enter the choices your provider expects. Each profile has a name and a configurable gap between tones. Tap a step to edit it or open its options to reorder or remove it.

| Step | What happens during the call |
|---|---|
| Send digits | Sends a saved sequence of `0–9`, `*` and `#`. Use this for menu choices or a reusable public meeting code. |
| Timed delay | Waits for the configured duration before the next step. |
| Interactive pause | Shows your prompt and waits until you tap **Continue**. |
| Private input | Shows your prompt, masks the digits you enter and waits for **Confirm and send**. Only the prompt is saved in the profile. |

For a recurring conference with a public meeting ID, replace the template's **Private input** step with **Send digits** containing the ID. Keep the final `#` if your conference bridge requires it.

During a connected call, open **Keypad → DTMF profiles**, select a saved profile, review its steps and tap **Start profile**. For carrier video, the keypad is under **More → Call keypad**. Profiles are available on the unlocked handset. **Stop**, leaving playback, putting the call on hold or switching calls discards the remaining sequence. To rehearse with a fictional caller, use **Settings → Call appearance → Call screen style → Preview active call**.

## Optional CachyOS integration

Install the matching signed PhoneBridge Companion APK on the same handset. In **Companion → Settings → Connection**, select a trusted desktop. Enable **Desktop Mode** and **Settings → Calls → Cellular calls** in Companion. That page shows **PhoneBridge Phone · Connected** once Companion has authenticated the PC and bound the local dialer. Existing Companion users keep their pairing. Desktop pairing, direct Wi-Fi, file sharing, sync and carrier-video sharing preferences all live in Companion.

The desktop talks to Companion over pinned TLS on Wi-Fi Direct. The PC hosts first-time pairing. A saved phone can host later connections when its desktop profile has the dedicated Wi-Fi station enabled. Companion talks to Phone through an explicitly addressed Android bound service protected by a signature permission. Each side checks the caller’s UID, package, signature, protocol version and session. The dialer publishes real Telecom changes and exposes the controls available for each call. If the desktop or Companion goes away during a call, Android and the Phone in-call controls retain the call. A returning Companion gets the current snapshot.

## Offline spam protection

Open **Settings → Caller ID and blocking** on the phone. **Warn** is the default. **Block known spam** rejects scores of 65 or higher and **Block high risk** rejects scores of 85 or higher. **Check a number** previews a decision without adding a call to the repeat counter. All lookups run on the handset.

- **Number rules** supports exact blocks, prefixes such as `+1202`, and whole-number wildcard patterns such as `+1202???01*`. A question mark matches one digit and an asterisk matches any number of digits. Use a country code when a rule should be independent of the handset region. **Allow a contact** opens the Android picker for a specific phone number. **Always allow saved contacts** covers the entire address book.
- **Reject numbers outside contacts** and **Reject private or withheld callers** are independent. Contact-based rules need Contacts access. The repeat exception lets a visible number through the outside-contacts rule on its second call within 15 minutes. A personal block or a blocking reputation score still applies. Android can withhold some calls from the screening service. Choose PhoneBridge Phone as the default dialer for its incoming SIM-call fallback. [Android call screening](https://developer.android.com/reference/android/telecom/CallScreeningService#onScreenCall(android.telecom.Call.Details))
- **Community lists** imports UTF-8 TXT (one number per line), CSV, or JSON arrays. Each file can contain up to 100,000 rows and weigh up to 8 MiB. TXT supports blank lines and `#` comments. A bare number defaults to known spam. A CSV row can contain `number,name,risk`, with an optional header. JSON accepts the existing `{"number":"+12025550183","name":"Example report","risk":1}` rows. Risk values are 0 for a business label, 1 for reported spam, and 2 for high risk. The plain-text format also accepts community-maintained E.164 blocklists. [Example community list format](https://github.com/Shalom-Karr/AI-Number-Blocklist)
- Importing a new copy with the same filename replaces that source in one transaction. A malformed or interrupted import preserves the previous version. Removing one list keeps overlapping entries from other sources. Your own reports and business labels take precedence over imported labels.
- **Decisions** consider allowlists first, then personal block rules, then reputation and the outside-contacts setting. A spam report starts at 65, a high-risk report at 90. A second reporting source adds 10, failed carrier verification adds 35, and repeated calls add 5 on the second call or 15 from the third. Scores stop at 100. Protected calls pass through. Android’s system blocked-number list is managed separately under **Android blocked numbers** and can take effect before PhoneBridge sees a call.

On a paired PC, open **Settings → Spam protection** in the standalone companion or Quickshell panel. The desktop can change screening options, manage personal rules, import or remove a list, and preview a number. Enable Desktop Mode and Cellular calls in Companion and select PhoneBridge Phone as the default dialer. Both interfaces edit the same policy on the phone.

## Call journal and SMS

Open **⋮ → Call journal** to search names, numbers, conversation notes and comma-separated tags. Open **Contact journal** from a contact or a visible number in Recents to see call counts, talk time, and notes across that contact’s saved numbers. Tap a dated call to annotate that conversation. The unlocked incoming call screen shows the contact note, or the latest call note when there is no general note.

The **Missed queue** groups outstanding calls. **Mark handled** clears the displayed occurrences. A later missed call puts that caller back in the queue. Marking a call handled keeps it in Android call history. Existing desktop follow-up reminders remain available under **Quick actions**.

**Settings → Backup and restore** includes CSV export and the existing JSON backup. Both include journal entries. Restoring JSON recovers missing notes and keeps newer local edits. CSV quotes multiline text and protects numbers and text beginning with spreadsheet formula characters.

Open **⋮ → Compose SMS**, or choose **Text** on a recent call or **Send message** on a contact. Enter one or more recipients, pick a contact number, and type the message. Drafts survive closing the app. The composer estimates SMS segments for the entered text and lets you choose an active SIM. **Review SMS → Send SMS** sends a separate carrier text to each recipient. The phone records Android’s send result for each part. **Open in messaging app** is available when Android or the carrier restricts direct SMS. [Android SMS API](https://developer.android.com/reference/android/telephony/SmsManager)

Enable **Companion → Messages → Desktop SMS drafts** and notifications to compose from the paired PC. Use **Messages → Compose SMS → Review on phone**, then open the handset notification to finish. To edit a synced contact, enable **Companion → Data sync → Contacts → Allow desktop contact editing** and grant Contacts write access. Open **Contacts → Edit contact** on the desktop. The phone checks for conflicting edits before saving.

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

Use the checked-in Gradle 9.9.3 wrapper, JDK 17, AGP 9.5.3, Kotlin 2.5.0 and Compose BOM 2026.12.00 on CachyOS. The project compiles against SDK 37.1, targets API 37 and supports API 35 and later. The following Fish commands build both debug APKs for this project and exercise its standalone UI on the physical Galaxy. `ACTION_DIAL` below opens an editable, fictional number.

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

### DTMF profile verification

The local debug build passed all 12 JVM tests. The debug lint report is clean with zero errors and zero warnings. The signed APK passed all 35 instrumentation tests on the USB Galaxy S26 Ultra running API 37. The DTMF cases exercised profile creation, editing, reordering, deletion, storage reload, timing, cancellation and fresh confirmation of private digits on each run. The suite checked the emitted sequence with synthetic digits. The profile library was also inspected through the handset's UI hierarchy and screenshot.

On a live incoming call from a Galaxy S24 FE, USB ADB operated the S26's in-call keypad. The S26 sent one manual tone, waited for **Continue**, sent two menu choices with a two-second delay and requested private input. After **Confirm and send**, playback completed. The listener on the S24 FE confirmed hearing the individual tones and the final pair. The voicemail and conference templates were exercised with synthetic inputs.

### Journal, SMS and call automation verification

The USB Galaxy S26 Ultra passed 31 dialer instrumentation tests. The Companion run passed 23 cases and skipped 25 scenarios that require opt-in fixtures or additional hardware. Its five provider tests passed, including conflict detection for contact edits and resolution of the signed desktop SMS draft activity. Both projects passed debug unit tests and lint.

SMS tests used fictional recipients. They exercised Unicode segmentation, persistent drafts, partial failures, duplicate-submit protection and Android sent callbacks without invoking a carrier send. Journal tests covered tag and Unicode search, incoming note display, CSV escaping, stale edits and the missed-call queue. The signed desktop spam-import fixture also passed over USB.

All 21 native desktop tests passed. The suite exercised incoming snapshots, real Lua and Fish interpreters, overlapping calls, disconnection, default input and output switching, per-application volume, and recovery after a worker crash on private PipeWire and D-Bus servers. The installed widget connected to the daemon. A live Galaxy Wi-Fi Direct acknowledgment and real carrier delivery remain unverified for this run. [Call automation configuration](../phonebridge/backend/README.md#call-automation)

### Spam protection verification

On the USB Galaxy S26 Ultra running API 37, all 26 Phone instrumentation tests passed. The spam tests covered rule precedence, privacy and emergency handling, missing contact access, repeat-call expiry and deduplication, a 50,000-row import, source replacement and rollback, the screening deadline, and editing a rule in the dialer. The desktop importer also sent a two-chunk fixture through ADB to the signed Companion and Phone services. The test verified the handset’s entry count and removed the fixture. The native desktop suite passed all 18 tests, including its authenticated transport and Qt controls.

With both debug apps and their test APKs installed, run the USB import check from the repository root. It uses the selected Galaxy while the paired desktop call client is disconnected. The regular product uses the saved Wi-Fi Direct connection.

```sh
python3 -B phonebridge/tools/verify_spam_import.py
ctest --test-dir phonebridge/backend/build -R desktop-spam-management --output-on-failure
```

These checks used fictional numbers. Live carrier rejection and a paired Wi-Fi Direct edit remain unverified for this run. The handset had Desktop Mode off and the separate Android caller-ID role was unassigned.
