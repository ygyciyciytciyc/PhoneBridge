# CachyOS native companion

The C++23 daemon serves PhoneBridge on the private Wi-Fi interface containing `10.77.42.1/29`. It binds its TLS listener to the group owner’s `p2p-*` interface and address. The Galaxy uses an OkHttp socket bound to its Wi-Fi Direct group. A valid local IP still requires the pinned desktop identity and an authorized phone key. The household network does not carry this connection. [Physical route verification](../DIRECT-WIFI.md)

## Build and installation

Run from the PhoneBridge project root in Fish. CMake uses Qt Core, Network and D-Bus, libsoup, OpenSSL, SQLite, libphonenumber, PipeWire, PulseAudio, GStreamer and libsndfile. NetworkManager negotiates the desktop group and its DHCP range. The fixture interpreter is `desktop/.venv/bin/python`.

```fish
cmake -S backend -B backend/build -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo
cmake --build backend/build --parallel 8
ctest --test-dir backend/build --parallel 3 --output-on-failure
python3 -B desktop/install.py
python3 -B backend/install.py --verify-restore
python3 -B backend/tests/direct_status.py
```

The installer snapshots managed widget files and the existing service and refuses to overwrite an unrecognized local edit. The service listens when a negotiated group becomes available. The previously selected Wi-Fi Direct peer and the desktop trust keys persist separately from release files.

## Local operations

The Quickshell phone widget uses `$XDG_RUNTIME_DIR/phonebridge/control.sock`. The user-only socket verifies peer UIDs. The native CLI can inspect status without displaying contacts or notification contents.

```fish
companionctl status
companionctl device.status.request
companionctl device.dialer.probe
companionctl backend.get_capabilities
companionctl audio.devices.list
companionctl pear.status
systemctl --user status phonebridge.service
```

New installations defer live call controls until enabled. `companionctl calls.arm '{"enabled":true}'` permits capability-advertised Android commands and desktop call alerts. `companionctl calls.arm '{"enabled":false}'` restores quiet testing. The selected phone app handles ringing, and Android Telecom handles cellular audio. Each outgoing command is checked for current permission, call state, expiry and duplication.

With PhoneBridge Phone selected as the default phone app, enable **Desktop Mode** and **Companion → Settings → Calls → Cellular calls**. The Calls page shows **PhoneBridge Phone · Connected**. A single authenticated connection carries the native dialer’s per-call IDs, capabilities, state and connection timestamps. **Answer**, **Decline**, **Hold**, **Resume** and **End call** wait for the corresponding Telecom state. A read-only `companionctl device.dialer.probe` reaches the dialer even with desktop call controls disarmed.

If Samsung Phone is selected instead, Companion can use the separate call-screening role and the optional **Phone answering fallback** for identified incoming calls. For that configuration, **PhoneBridge call controls** Accessibility can observe the elapsed timer on Samsung’s in-call screen. The default dialer’s Telecom service supplies this information directly when PhoneBridge Phone is selected.

Call signaling crosses the direct Wi-Fi link. Android provides the phone's call-audio endpoints. PhoneBridge Phone asks the widget to confirm that its incoming card is visible for this call before keeping the locked handset asleep. If presentation is lost while ringing, Phone restores its local alert. [Android call-screening response](https://developer.android.com/reference/android/telecom/CallScreeningService.CallResponse.Builder#setSilenceCall(boolean))

## Call automation

Run `companionctl watch` to subscribe to local IPC events. `companionctl automation.get` returns the rules, private scripts directory, and audio policy currently requested by active calls. To install rules, save a JSON file and run `companionctl automation.set - < rules.json`. The daemon validates and persists the whole file. An empty `{"rules":[]}` disables custom actions. Existing ringtone and media preferences still work without rules.

```json
{
  "rules": [
    {
      "on": "call.incoming",
      "match": {"provider": "cellular"},
      "actions": [
        {"type": "media.pause"},
        {"type": "audio.switch", "output": "alsa_output.your_headset"},
        {"type": "audio.duck", "application": "Music Player", "percent": 25},
        {"type": "lua", "file": "ring.lua"}
      ]
    },
    {"on": "call.ended", "actions": [{"type": "fish", "file": "finished.fish"}]}
  ]
}
```

Use actual PipeWire node names from `wpctl status -n` for `output` or `input`. Ducking matches the exact PipeWire application name, ID, or process binary and scales each playback channel by the specified percentage. New matching streams join an active call. With overlapping calls, the newest matching route and lowest matching volume percentage apply. When the last owner releases a setting, the worker restores its prior value and preserves subsequent manual adjustments. Unconfigured device defaults return to automatic selection.

Scripts are local files in the `scripts` directory reported by `automation.get`. Install `lua` or `fish` for the languages you use. Each invocation receives one JSON object on stdin with `event` and `call`, plus `PHONEBRIDGE_EVENT`, `PHONEBRIDGE_CALL_ID` and `PHONEBRIDGE_NUMBER` environment variables. A script runs for up to ten seconds. Script outcomes and audio errors appear in `companionctl watch`.

For example, `ring.lua` can run `local event = os.getenv("PHONEBRIDGE_EVENT")` and use Lua’s standard libraries. A `finished.fish` script can run `notify-send "PhoneBridge" "Call ended"`. Rules support `call.incoming`, `call.active`, `call.ended` and `call.lost`. A disconnect triggers `call.lost`. An empty match accepts all eligible calls, or match exact `provider`, `direction`, `number` or `simId` values. Desktop Mode must be active on the authenticated phone. The engine skips protected calls and reconciles incoming snapshots when a connection resumes.

## Media and stored data

Existing desktop ringtone settings support synchronized audio, imported files, built-ins and Pear. Previews last 20 seconds and Pear excerpts can start up to 240 seconds into a song. Greeting recording, file import, text-to-speech, per-number defaults and playback of saved messages are local desktop features. Call-audio injection and collection are unavailable over the direct Wi-Fi link.

The private desktop state directory stores identity, trust, contact metadata and cached assets. The daemon stages incoming snapshots and checks assets against SHA-256. Room stores the phone's observed calls and replay journal. Explicit commands for the mailbox, history, contacts and notification actions operate on the selected peer. Access to personal data is opt-in. The desktop service preserves idle media and local audio settings across a transport change.

The migration has a checked rollback bundle and a backup of the previous signed phone app. The original implementation and its previous hardware test reports are retained in Git. [Rollback procedure](../DIRECT-WIFI.md#rollback)
