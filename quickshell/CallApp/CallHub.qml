import Quickshell
import Quickshell.Io
import qs.AttachedPanels

Scope {
    id: hub
    LivePhoneBridge { id: liveBridge }
    PhoneBook { id: directory; live: liveBridge }
    VoicemailStore { id: greetings; book: directory }
    CallSession { id: call; book: directory; voicemailStore: greetings }
    BridgeCallCard { id: carrier; live: liveBridge }
    RingtoneAudio { id: ring; live: liveBridge; session: call; book: directory }
    function play(key, party): bool {
        if (carrier.hasCard || !call.play(key,party)) return false
        if (PanelState.current) PanelState.dismiss(PanelState.current)
        return true
    }
    PhoneCompanion {
        id: companion; live: liveBridge; book: directory; session: call; sound: ring
        onDialRequested: (mode,party) => { if (liveBridge.action("call.dial",{number:directory.key(party.number),video:mode==="video"})) companion.close() }
        onRingRequested: party => { if (!call.hasCard) hub.play("incoming-voice",party) }
    }
    IpcHandler {
        target: "phone-companion"
        function open(): void { companion.open() }
        function sharing(): void { companion.page="sharing"; companion.open() }
        function page(): string { return companion.isOpen ? companion.page : "closed" }
    }
    CallPicker { session: call; onChosen: key => hub.play(key) }
    CallCard { preview: call; bridge: carrier }
    IpcHandler {
        target: "call-previews"
        function picker(): void { PanelState.toggle("call-picker") }
        function play(scenario: string): bool { return hub.play(scenario) }
        function status(): string {
            return JSON.stringify({temporary: call.temporaryKey, live: call.liveMode, started: call.startedAt,
                minimized: call.minimized, voicemailMenu: call.voicemailMenu, voicemailReceipt: false,
                muted: call.muted, camera: call.camera, page: call.toolsPage, voicemailActive: !!call.mailbox, ringtoneSource: ring.prefs.source})
        }
    }
}
