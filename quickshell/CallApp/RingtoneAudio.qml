import QtQuick
import QtCore
import Quickshell
import Quickshell.Io
import Quickshell.Services.Mpris

Scope {
    id: audio
    required property CallSession session
    required property PhoneBook book
    required property LivePhoneBridge live
    readonly property var sources: [
        {key:"phone", name:"Synchronize with phone", caption:"Use the ringtone shared by your phone", icon:"device"},
        {key:"local", name:"Local audio file", caption:"MP3, WAV, FLAC, OGG", icon:"music"},
        {key:"pear", name:"Pear Desktop", caption:"YouTube Music song or playlist", icon:"disc"},
        {key:"builtin", name:"Built-in ringtone", caption:"Use the application default", icon:"bell"},
        {key:"silent", name:"Silent", caption:"Visual notifications only", icon:"bell-off"}
    ]
    readonly property var defaults: ({source:"builtin",localPath:"",pearUrl:"",start:30,volume:65,
        output:"auto",fade:true,contacts:true,pause:true,resume:true,overrides:{}})
    property var prefs: defaults
    property string message: ""
    property string prepMessage: ""
    property string playbackMode: ""
    readonly property bool auditioning: playbackMode === "preview" || playbackMode === "greeting-preview"
    readonly property bool realRing: live.connected && live.incoming && !live.desktop.nativeMedia
    readonly property string sharedTone: live.tone(realRing ? live.current.number : "")
    readonly property bool quietProfile: prefs.source === "silent" || (prefs.source === "phone" && !sharedTone)
    readonly property string ringingCall: realRing ? "live/"+live.current.id : session.incoming || session.outgoing
        ? session.temporaryKey + "/" + (session.temporaryId || session.serial) : ""
    property string activeRingKey: ""
    property string previewAsset: ""
    property int token: 0
    property bool initialized: false
    property bool backendReady: false
    property var queue: []
    property var pausedPlayers: []
    property bool mediaHeld: false
    readonly property bool inConversation: (live.connected && !live.desktop.nativeMedia && live.calls.length>0) || session.inCall || !!session.mailbox || session.outgoing || session.incoming
    readonly property string sourceName: sources.find(s => s.key === prefs.source)?.name || "Built-in ringtone"
    readonly property var pear: Mpris.players.values.find(p => /youtube.?music|pear.?desktop/i.test([p.dbusName,p.identity,p.desktopEntry].join(" "))) || null
    Settings { id: storage; location: StandardPaths.writableLocation(StandardPaths.GenericDataLocation) + "/quickshell/phone-ringtone.ini" }
    Settings { id: runtime; location: StandardPaths.writableLocation(StandardPaths.RuntimeLocation) + "/quickshell-phone-audio.ini" }

    function read(store,key,fallback) {
        try { return JSON.parse(store.value(key,JSON.stringify(fallback))) ?? fallback } catch (e) { return fallback }
    }
    function setPref(key,value) {
        if (prefs[key] === value) return
        prefs = Object.assign({},prefs,{[key]:value})
        storage.setValue("preferences",JSON.stringify(prefs)); storage.sync()
        if (key === "volume") {
            if (worker.running || queue.length) send({op:"level",volume:value})
        } else if (["source","output","fade","contacts","localPath","pearUrl","start","overrides"].includes(key)) {
            if (auditioning || activeRingKey || quietProfile) stop()
            scheduleRinging()
            message = ""
            if (key === "pearUrl" || key === "start") prepMessage = ""
        }
        if (key === "pause" || key === "resume") scheduleMediaUpdate()
    }
    function overrideFor(number) { return prefs.overrides[book.key(number)] || "" }
    function assign(number,path) {
        const overrides = Object.assign({},prefs.overrides), id = book.key(number)
        if (!id) return
        if (path.trim()) overrides[id]=path.trim()
        else delete overrides[id]
        setPref("overrides",overrides)
    }
    function send(cmd) {
        const line=JSON.stringify(cmd)+"\n"
        if (backendReady) worker.write(line)
        else { queue=queue.concat([line]); if (!worker.running) worker.running=true }
    }
    Process {
        id: worker; command: ["python3","-B",Quickshell.shellPath("CallApp/ringtone_audio.py")]
        stdinEnabled: true
        onStarted: { audio.backendReady=true; for (const line of audio.queue) write(line); audio.queue=[] }
        onExited: (code,status) => {
            audio.backendReady=false; audio.playbackMode=""; audio.previewAsset=""
            if (code && audio.initialized) audio.message="Audio service stopped. Press Preview to retry."
        }
        stdout: SplitParser {
            onRead: line => {
                let info
                try { info=JSON.parse(line) } catch (error) { return }
                if (info.event === "prepared") {
                    if (audio.prefs.pearUrl === info.url && audio.prefs.start === info.start) audio.prepMessage=info.text
                } else if (info.event === "invalid") audio.prepMessage=info.text
                else if (info.token === audio.token) {
                    if (info.text && (audio.auditioning || info.event === "error")) audio.message=info.text
                    if (info.event === "finished") {
                        audio.playbackMode=""; audio.previewAsset=""
                        if (!audio.activeRingKey) audio.scheduleRinging()
                    }
                }
            }
        }
    }
    function stop() {
        const wasPreview = auditioning
        token++; playbackMode=""; previewAsset=""; activeRingKey=""
        if (worker.running || queue.length) send({op:"stop"})
        if (wasPreview) scheduleRinging()
    }
    function play(mode, contactPath = "", greeting = null) {
        const contactPreview = mode === "preview" && !!contactPath
        const cfg = contactPreview ? Object.assign({}, prefs, {source:"local",localPath:contactPath}) : prefs.source==="phone" && sharedTone ? Object.assign({},prefs,{source:"local",localPath:sharedTone}) : prefs
        token++; playbackMode=mode; previewAsset=greeting?.asset || ""
        activeRingKey = mode === "ring" || mode === "ringback" ? ringingCall : ""
        message = auditioning ? "Starting preview…" : ""
        send({op:"play",token,mode,
              config:{source:cfg.source,localPath:cfg.localPath,pearUrl:cfg.pearUrl,
                      start:cfg.start,volume:cfg.volume,output:cfg.output,fade:cfg.fade},
              override:contactPath,greeting:greeting})
    }
    function previewGreeting(greeting) {
        if (auditioning && previewAsset === greeting.asset) { stop(); message=""; return }
        if (!session.voicemailStore.recording) play("greeting-preview","",greeting)
    }
    function preview(number) {
        if (auditioning) { stop(); message="Preview stopped"; return }
        const custom = number ? overrideFor(number) : ""
        if (!session.voicemailStore.recording && (custom || !quietProfile)) play("preview",custom)
    }
    function scheduleRinging() { Qt.callLater(updateRinging) }
    function updateRinging() {
        if (!initialized || !session.restored) return
        if (!ringingCall || quietProfile || session.voicemailStore.recording) {
            if (activeRingKey) stop()
        } else if (!auditioning && activeRingKey !== ringingCall) {
            const custom = (realRing || session.incoming) && prefs.contacts ? overrideFor(realRing ? live.current.number : session.temporaryParty.number) : ""
            play(realRing || session.incoming ? "ring" : "ringback",custom)
        }
    }
    function playCue(cue) {
        if (!initialized || !session.restored) return
        if (cue && !quietProfile && !session.voicemailStore.recording) play(cue)
        else if (!auditioning) stop()
    }
    onRingingCallChanged: scheduleRinging()
    function prepare() {
        if (!prefs.pearUrl.trim()) { prepMessage="Enter a YouTube Music song or playlist URL."; return }
        prepMessage="Preparing a 20-second excerpt…"; send({op:"prepare",url:prefs.pearUrl,start:prefs.start})
    }
    property var pearResults: []
    function searchPear(query) {
        if (query.trim()) live.send({op:"pear.search", payload:{query:query.trim()}})
    }
    function usePearTrack() {
        if (live.desktop.nativeMedia) live.send({op:"pear.current"})
        else useMprisTrack()
    }
    Connections {
        target: audio.live
        function onPearResult(result) {
            if (result.operation === "pear.search") {
                audio.pearResults = result.tracks || []
                audio.prepMessage = result.ok ? (audio.pearResults.length ? "" : "No tracks found.") : "Pear search is unavailable."
            } else if (result.operation === "pear.current") {
                const url = result.data?.url || ""
                if (url) { audio.setPref("pearUrl",url); audio.prepare() }
                else audio.useMprisTrack()
            }
        }
        function onPreferencesChanged(name) {
            if (name === "phone-ringtone") { storage.sync(); audio.prefs=Object.assign({},audio.defaults,audio.read(storage,"preferences",{})) }
        }
    }
    function useMprisTrack() {
        const metadata=pear?.metadata || {}
        let url=String(metadata["xesam:url"] || "")
        if (!url.startsWith("https://")) {
            const id=String(metadata["mpris:trackid"] || "").split("/").pop()
            url=/^[a-zA-Z0-9_-]{11}$/.test(id) ? "https://music.youtube.com/watch?v="+id : ""
        }
        if (!url) { prepMessage="Play a track in Pear Desktop or paste its URL."; return }
        setPref("pearUrl",url); prepare()
    }
    function mediaId(p) {
        const m=p.metadata || {}
        return String(m["xesam:url"] || m["mpris:trackid"] || "") + "|" + String(p.trackTitle || "")
    }
    function saveMedia() {
        runtime.setValue("media",JSON.stringify({held:mediaHeld,players:pausedPlayers}));runtime.sync()
    }
    function updateMedia() {
        if (!initialized || !session.restored) return
        if (inConversation) {
            releaseLater.stop()
            if (!prefs.pause || mediaHeld) return
            const players=Mpris.players.values.filter(p => p.isPlaying && p.canPause)
            pausedPlayers=players.map(p => ({name:p.dbusName,track:mediaId(p)}))
            mediaHeld=true; saveMedia()
            for (const p of players) p.pause()
        } else if (mediaHeld && !releaseLater.running) releaseLater.start()
    }
    function releaseMedia() {
        if (inConversation) return
        const held=pausedPlayers
        pausedPlayers=[]; mediaHeld=false; saveMedia()
        if (!prefs.resume) return
        for (const record of held) {
            const p=Mpris.players.values.find(p => p.dbusName === record.name)
            if (p && p.canPlay && p.playbackState === MprisPlaybackState.Paused && mediaId(p) === record.track) p.play()
        }
    }
    Timer { id: releaseLater; interval: 180; onTriggered: audio.releaseMedia() }
    function scheduleMediaUpdate() { Qt.callLater(updateMedia) }
    onInConversationChanged: scheduleMediaUpdate()
    Connections {
        target: audio.session
        function onRestoredChanged() { audio.scheduleMediaUpdate(); audio.scheduleRinging() }
        function onCueRequested(cue) { audio.playCue(cue) }
    }
    Connections {
        target: audio.session.voicemailStore
        function onRecordingChanged() { audio.scheduleRinging() }
    }
    Component.onCompleted: {
        prefs=Object.assign({},defaults,read(storage,"preferences",{}))
        const held=read(runtime,"media",{})
        pausedPlayers=held.players || [];mediaHeld=!!held.held
        initialized=true;scheduleMediaUpdate();scheduleRinging()
    }
}
