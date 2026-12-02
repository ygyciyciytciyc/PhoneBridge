import QtQuick
import QtCore
import Quickshell

Scope {
    id: call
    signal cueRequested(string cue)
    property bool restored: false
    property PhoneBook book: null
    required property VoicemailStore voicemailStore
    readonly property var demoParty: ({name: "Alex Chen", number: "+49 170 555 0184"})
    readonly property string device: "Phone · S26 Ultra"
    readonly property int timeoutMs: 10000
    readonly property var groups: [
        { title: "Incoming call", options: ["incoming-voice", "incoming-video"], labels: ["Voice", "Video"] },
        { title: "Outgoing call", options: ["outgoing-voice", "outgoing-video"], labels: ["Voice", "Video"] },
        { title: "Switch to video", options: ["request-received", "request-sent"], labels: ["Received", "Sent"] },
        { title: "In call", options: ["live-voice", "live-video"], labels: ["Voice", "Video"] }
    ]
    property string temporaryKey: ""
    property var temporaryParty: demoParty
    property string temporaryId: ""
    property string liveMode: ""
    property var liveParty: demoParty
    property string liveId: ""
    property double startedAt: 0
    property var mailbox: null
    property double deadline: 0
    property double now: Date.now()
    property bool voicemailMenu: false
    property bool minimized: false
    property bool muted: false
    property bool speaker: true
    property bool camera: true
    property bool sharing: false
    property bool swapped: false
    property string toolsPage: ""
    property string digits: ""
    property int serial: 0
    readonly property bool inCall: !!liveMode
    readonly property bool hasCard: inCall || !!temporaryKey || !!mailbox
    readonly property bool incoming: temporaryKey.startsWith("incoming-")
    readonly property bool outgoing: temporaryKey.startsWith("outgoing-")
    readonly property bool received: temporaryKey === "request-received"
    readonly property string contact: liveParty.name || liveParty.number
    readonly property string temporaryContact: temporaryParty.name || temporaryParty.number || "Unknown caller"
    readonly property string elapsed: clock(startedAt)
    function clock(start) {
        const total = start ? Math.max(0, Math.floor((now-start)/1000)) : 0
        const pad = n => String(n).padStart(2, "0")
        const minutes = Math.floor(total/60)
        return (minutes >= 60 ? Math.floor(minutes/60) + ":" + pad(minutes%60) : pad(minutes)) + ":" + pad(total%60)
    }

    property url storageFile: StandardPaths.writableLocation(StandardPaths.RuntimeLocation) + "/quickshell-call-preview.ini"
    Settings { id: memory; location: call.storageFile }
    function save() {
        const active = inCall ? {mode: liveMode, start: startedAt, party: liveParty, id: liveId, muted, speaker, camera, sharing, swapped, minimized} : null
        const pending = incoming || outgoing ? {key: temporaryKey, party: temporaryParty, id: temporaryId, deadline} : null
        memory.setValue("activeCall", JSON.stringify(active))
        memory.setValue("pendingCall", JSON.stringify(pending))
        memory.setValue("mailbox", JSON.stringify(mailbox))
        memory.sync()
    }
    function read(key) {
        try { return JSON.parse(memory.value(key, "null")) } catch (error) { return null }
    }
    Component.onCompleted: Qt.callLater(restore)
    function restore() {
        const active = read("activeCall")
        if (active && ["voice","video"].includes(active.mode) && active.start > 0) {
            liveParty = active.party || demoParty; liveId = active.id || ""
            startedAt = active.start; muted = !!active.muted; speaker = !!active.speaker
            camera = !!active.camera; sharing = !!active.sharing; swapped = !!active.swapped
            minimized = !!active.minimized; liveMode = active.mode
        }
        const savedMail = read("mailbox")
        if (savedMail?.party?.number && savedMail.start > 0) mailbox = savedMail
        const pending = read("pendingCall")
        if (pending?.party && /^(incoming|outgoing)-(voice|video)$/.test(pending.key)) {
            temporaryParty = pending.party; temporaryId = pending.id || ""; temporaryKey = pending.key
            deadline = pending.deadline; now = Date.now()
            if (deadline <= now) expire()
            else { expiry.interval = Math.max(1, Math.ceil(deadline-now)); expiry.restart() }
        }
        book?.reconcile(liveId, temporaryId); restored = true
    }

    function resetTemporary() {
        expiry.stop(); temporaryKey = ""; temporaryId = ""; deadline = 0; voicemailMenu = false
    }
    function clearTemporary(playEndTone = true) {
        if (!temporaryKey) return
        if (incoming || outgoing)
            book?.update(temporaryId, {status: incoming ? "Declined" : "Canceled"})
        resetTemporary(); save()
        if (playEndTone) cueRequested("ended")
    }
    function arm(milliseconds) {
        now = Date.now(); deadline = now + milliseconds
        expiry.interval = milliseconds; expiry.restart()
    }
    function dial(mode, party) {
        if (hasCard || !["voice","video"].includes(mode) || !book?.dialable(party?.number)) return false
        return play("outgoing-" + mode, party)
    }
    function play(key, party) {
        if (!groups.some(g => g.options.includes(key)) || (mailbox && key.startsWith("outgoing-"))) return false
        if (temporaryKey) clearTemporary(false)
        const target = party || (key.startsWith("request-") && inCall ? liveParty : demoParty)
        if (key.startsWith("live-")) beginLive(key.slice(5), target)
        else {
            temporaryParty = target; toolsPage = ""; temporaryKey = key
            if (incoming || outgoing)
                temporaryId = book?.start(target, incoming ? "incoming" : "outgoing", key.endsWith("video") ? "video" : "voice") || ""
            arm(timeoutMs); serial++; save()
            if (key.startsWith("request-")) cueRequested("request")
        }
        return true
    }
    function beginLive(mode, party) {
        const modeChanged = liveMode !== mode
        if (!inCall) {
            liveParty = party || temporaryParty; liveId = temporaryId || book?.start(liveParty, "outgoing", mode) || ""
            startedAt = Date.now(); muted = false; speaker = true
            camera = true; sharing = false; swapped = false; digits = ""
        }
        if (mode === "voice") sharing = false
        now = Date.now(); minimized = false; toolsPage = ""; liveMode = mode
        book?.update(liveId, {status: "In call", mode})
        resetTemporary(); serial++; save()
        if (modeChanged) cueRequested("connected")
    }
    function answer() {
        if (incoming && !inCall) beginLive(temporaryKey.endsWith("video") ? "video" : "voice", temporaryParty)
    }
    function expire() {
        if (!temporaryKey) return
        if (outgoing) { reachVoicemail(); return }
        if (incoming) { sendToVoicemail(); return }
        clearTemporary()
    }
    function reachVoicemail() {
        if (!outgoing || mailbox) return
        now = Date.now()
        mailbox = {party: temporaryParty, id: temporaryId, start: now, mode: temporaryKey.endsWith("video") ? "video" : "voice"}
        book?.update(temporaryId, {status: "Reached voicemail", mailbox: true})
        resetTemporary(); serial++; save()
        cueRequested(voicemailStore.prefs.beep ? "beep" : "")
    }
    function touchOptions() {
        if (incoming || outgoing) { arm(timeoutMs); save() }
    }
    function toggleOptions() {
        voicemailMenu = !voicemailMenu
        touchOptions()
    }
    function sendToVoicemail(id, remember) {
        if (!incoming) return
        const number = temporaryParty.number
        const greeting = voicemailStore.lookup(id) || voicemailStore.forNumber(number)
        if (remember) voicemailStore.assign(number, greeting.id)
        book?.update(temporaryId, {status: "Sent to voicemail", mailbox: true,
                                  greetingId: greeting.id, greetingName: greeting.name})
        resetTemporary(); save()
        cueRequested(voicemailStore.beepFor(greeting) ? "beep" : "")
    }
    function hangUpVoicemail() {
        if (!mailbox) return
        book?.update(mailbox.id, {duration: Math.max(0, Math.floor((Date.now() - mailbox.start)/1000))})
        mailbox = null; save(); cueRequested("ended")
    }
    function respondToUpgrade(accept) { if (received) beginLive(accept ? "video" : "voice", temporaryParty) }
    function endCall() {
        if (!inCall) return
        book?.update(liveId, {status: "Completed", duration: Math.max(0, Math.floor((Date.now()-startedAt)/1000))})
        if (temporaryKey.startsWith("request-")) resetTemporary()
        liveMode = ""; liveId = ""; startedAt = 0; minimized = false; toolsPage = ""; digits = ""; save()
        cueRequested("ended")
    }
    function fold() { minimized = !minimized; toolsPage = ""; save() }
    function control(action) {
        if (!inCall) return
        switch (action) {
        case "mute": muted = !muted; break
        case "speaker": speaker = !speaker; break
        case "camera": camera = !camera; break
        case "share": sharing = !sharing; break
        case "layout": swapped = !swapped; break
        case "video": play("request-sent"); return
        case "voice": beginLive("voice", liveParty); return
        case "keypad": case "more": toolsPage = toolsPage === action ? "" : action; return
        }
        save()
    }
    Timer { id: expiry; onTriggered: call.expire() }
    Timer {
        interval: 250; repeat: true; running: call.hasCard
        onTriggered: {
            call.now = Date.now()
            if (call.temporaryKey && call.now >= call.deadline) call.expire()
        }
    }
}
