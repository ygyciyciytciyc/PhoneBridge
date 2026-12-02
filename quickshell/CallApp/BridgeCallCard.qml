import QtQuick
import Quickshell

Scope {
    id: carrier
    required property LivePhoneBridge live
    readonly property var call: live.current || ({})
    readonly property bool hasCard: live.connected && !!call.id
    readonly property string device: live.status.model || "PhoneBridge Phone"
    readonly property var temporaryParty: ({name:call.contactName || "", number:call.number || ""})
    readonly property string contact: temporaryParty.name || temporaryParty.number || "Unknown caller"
    readonly property string temporaryContact: contact
    readonly property bool incoming: hasCard && ["INCOMING","RINGING","WAITING"].includes(call.state) && call.direction !== "outgoing"
    readonly property bool outgoing: hasCard && ["DIALING","CONNECTING"].includes(call.state) && !incoming
    readonly property bool received: has("video.accept") && has("video.reject")
    readonly property double requestedAt: call.videoRequestedAt || 0
    property double dismissedAt: 0
    readonly property bool waitingForVideo: hasCard && requestedAt > 0 && requestedAt !== dismissedAt
    readonly property string mode: call.videoState === "video" ? "video" : "voice"
    readonly property bool inCall: hasCard && !incoming && !outgoing
    readonly property string liveMode: inCall ? mode : ""
    readonly property string temporaryKey: incoming ? "incoming-"+mode : outgoing ? "outgoing-"+mode : received ? "request-received" : waitingForVideo ? "request-sent" : ""
    readonly property var mailbox: null
    readonly property bool muted: live.handsetMuted
    readonly property bool speaker: call.audioRoute === "speaker"
    readonly property bool camera: false
    readonly property bool sharing: false
    readonly property bool swapped: false
    readonly property string videoSource: live.videoId === call.id ? live.videoSource : ""
    readonly property string elapsed: {
        if (call.state === "HOLDING") return "On hold"
        if (call.state === "DISCONNECTING") return "Ending call"
        if (!call.connectedAt) return "In call"
        const seconds = Math.max(0, Math.floor((now-call.connectedAt)/1000))
        return Math.floor(seconds/60) + ":" + String(seconds%60).padStart(2,"0")
    }
    property double now: Date.now()
    Timer { interval: 1000; repeat: true; running: carrier.inCall; triggeredOnStart: true; onTriggered: carrier.now = Date.now() }
    property bool minimized: false
    property bool voicemailMenu: false
    property string toolsPage: ""
    property string digits: ""
    property int serial: 0
    readonly property string callId: call.id || ""
    readonly property string stage: callId+"/"+temporaryKey+"/"+liveMode
    onStageChanged: { serial++; voicemailMenu = false }
    onCallIdChanged: { dismissedAt=0; minimized=false; toolsPage=""; digits="" }
    function has(action) {
        return hasCard && live.desktop.callsArmed !== false && !call.protected &&
            (action === "open" || (call.capabilities || []).includes(action))
    }
    function send(action, extra) {
        return has(action) && live.control(action, extra || {})
    }
    function canControl(action) {
        switch (action) {
        case "mute": return has("mute")
        case "speaker": return has(speaker ? "transfer.phone" : "transfer.speaker")
        case "keypad": return has("dtmf")
        case "video": return has("video.request")
        case "voice": return has("video.disable")
        case "more": return true
        default: return false
        }
    }
    function control(action) {
        if (!canControl(action)) return
        switch (action) {
        case "mute": send("mute",{muted:!muted}); break
        case "speaker": send(speaker ? "transfer.phone" : "transfer.speaker"); break
        case "keypad": case "more": toolsPage = toolsPage === action ? "" : action; break
        case "video": send("video.request"); break
        case "voice": send("video.disable"); break
        }
    }
    function tone(digit) { if (send("dtmf",{tone:digit})) digits=(digits+digit).slice(-36) }
    function answer() { send("answer",{receiveVideo:mode === "video" && has("answer.video")}) }
    function clearTemporary() { if (incoming) send("reject"); else if (outgoing) send("hangup"); else if (waitingForVideo) dismissedAt=requestedAt }
    function respondToUpgrade(accept) { send(accept ? "video.accept" : "video.reject") }
    function endCall() { send("hangup") }
    function toggleOptions() { voicemailMenu=!voicemailMenu }
    function fold() { minimized=!minimized; toolsPage="" }
}
