import QtQuick
import QtCore

Item {
    id: live
    required property QtObject worker
    required property string stateHome
    signal noticeListReceived(var entries, bool announce)
    function updateNotices(entries, announce) { notices = entries; noticeListReceived(entries, announce) }
    property var devices: []
    property string pairingBaseline: ""
    function manage(op,id,changes) { send({op:op,payload:Object.assign({id:id},changes || {})}) }
    function dial(mode,party,number) {
        const payload={number:number,video:mode==="video"}
        if(party.deviceId)payload.deviceId=party.deviceId
        if(party.simId)payload.simId=party.simId
        return action("call.dial",payload)
    }
    property bool connected: false
    property var calls: []
    property var notices: []
    property var contacts: []
    property var history: []
    property var ringtones: []
    property var mailbox: []
    property alias voicemailDelay: preferences.voicemailDelay
    Settings { id: preferences; location: StandardPaths.writableLocation(StandardPaths.GenericDataLocation)+"/quickshell/phonebridge.ini"; property int voicemailDelay: 0 }
    property var status: ({})
    property var shareState: ({})
    property var capabilities: ({})
    property var desktop: ({})
    property var voice: ({})
    property var shareDiscovery: ({})
    property var clipboardState: ({})
    signal clipboardHistoryReceived(string search, var rows, var devices)
    property string sharingNotice: ""
    property string message: ""
    property string qr: ""
    property double expires: 0
    property string selectedId: ""
    property string videoId:""
    property string videoSource:""
    property string upgradeId:""
    property bool handsetMuted:false
    readonly property var current: calls.find(c=>c.id === selectedId) || calls.find(c=>c.state === "INCOMING") || calls[0] || null
    readonly property bool incoming: !!current && ["INCOMING","RINGING"].includes(current.state) && current.direction !== "outgoing"
    signal presentationRequested(string callId)
    signal spamEvent(string event, var data)
    signal smsDraftFinished(bool ok, string reason)
    signal contactEditFinished(bool ok, string reason)
    signal pearResult(var result)
    signal preferencesChanged(string name)
    function send(value) { if (worker.running) worker.write(JSON.stringify(value)+"\n") }
    function action(type,payload) {
        if (!connected) { message = "PhoneBridge is disconnected."; return false }
        if (type.startsWith("call.") && desktop.callsArmed === false) { message = "Live calls are deferred for testing."; return false }
        message=""; send({op:"action",type:type,payload:payload || {}}); return true
    }
    function control(type, extra) { return current && action("call."+type,Object.assign({callId:current.id},extra || {})) }
    function pair() { message=""; pairingBaseline=devices.map(d=>d.id).join(","); send({op:"invite"}) }
    function tone(number) {
        const digits = s=>String(s||"").replace(/[^0-9+]/g,"")
        const contact = contacts.find(c=>(c.numbers||[]).some(n=>digits(n.normalized)===digits(number)||digits(n.raw)===digits(number)))
        const row = (contact?.ringtone ? ringtones.find(t=>t.id===contact.ringtone && t.available) : null)
                    || (current?.simId ? ringtones.find(t=>t.id==="sim:"+current.simId && t.available) : null)
                    || ringtones.find(t=>t.id==="default" && t.available)
        if (!row || !/^[A-Za-z0-9_-]{43}$/.test(row.hash)) return ""
        return stateHome+"/phonebridge/assets/"+row.hash
    }
    Timer { interval: 1000; repeat: true; running: !!live.qr
        onTriggered: if(Date.now()/1000>live.expires) live.qr="" }
    Component.onCompleted: worker.running = true
    Connections {
        target: live.worker
        function onExited(code, status) {
            live.devices=[]; live.connected=false; live.calls=[]; live.shareState={}; live.shareDiscovery={}; live.clipboardState={}; live.sharingNotice=""
            live.updateNotices([], false)
            restart.start()
        }
        function onLineRead(line) {
            let m;try{m=JSON.parse(line)}catch(e){return}
            const d=m.data || {}
            if (m.event === "spam.state" || m.event === "spam.preview" || (m.event === "result" && String(d.operation || "").startsWith("spam."))) {
                live.spamEvent(m.event, d)
                return
            }
            if(m.event==="state"){
                live.devices=d.devices || []; live.connected=!!d.connected; live.calls=d.calls || []; live.status=d.status||{};live.desktop=d.desktop||{};live.shareState=d.sharing||{};live.voice=d.voice||{};live.shareDiscovery=d.shareDiscovery||{};live.clipboardState=d.clipboard||{}
                live.capabilities=d.capabilities||{};live.updateNotices(d.notifications||[], false)
                if(live.videoId && !live.calls.some(c=>c.id===live.videoId && c.state==="ACTIVE" && c.videoState==="video" && !c.protected)) {live.videoId="";live.videoSource=""}
                if(live.connected && live.qr && live.devices.map(d=>d.id).join(",")!==live.pairingBaseline) live.qr=""
                if(!live.connected){live.videoSource="";live.videoId="";live.upgradeId=""}
            } else if(m.event==="directory"){live.contacts=d.contacts||[];live.history=d.history||[];live.ringtones=d.ringtones||[];live.mailbox=d.mailbox||[]}
            else if(m.event==="video" && (d.jpeg || live.videoId===d.id)){live.videoId=d.jpeg?d.id:"";live.videoSource=d.jpeg?"data:image/jpeg;base64,"+d.jpeg:""}
            else if(m.event==="call.video.requested")live.upgradeId=d.callId||""
            else if(m.event==="call.video.changed" && live.upgradeId===d.callId)live.upgradeId=""
            else if(m.event==="call.audio.changed" && typeof d.muted==="boolean")live.handsetMuted=d.muted
            else if(m.event==="notices")live.updateNotices(d, true)
            else if(m.event==="pear") live.pearResult(d)
            else if(m.event==="preferences.changed")live.preferencesChanged(d.name || "")
            else if(m.event==="present")live.presentationRequested(d.id)
            else if(m.event==="pairing"){live.qr=""; live.expires=d.expires;live.qr="file://"+d.path+"?t="+Date.now()}
            else if(m.event==="result"){
                const op=d.operation || ""
                if (op === "clipboard.history" && d.ok) { live.clipboardHistoryReceived(d.search || "", d.rows || [], d.devices || []); return }
                if (op === "sms.compose") live.smsDraftFinished(!!d.ok, d.reason || "")
                if (op === "contacts.edit") live.contactEditFinished(!!d.ok, d.reason || "")
                if (op.startsWith("files.") || op.startsWith("clipboard.") || op==="p2p.choose") {
                    live.sharingNotice=d.ok ? (op==="clipboard.push"?"Clipboard sent.":op==="files.name"?"PC sharing name saved.":"")
                                             : (d.reason || "The sharing action could not be completed.")
                    if(op==="p2p.choose")live.message=d.ok?"":live.sharingNotice
                } else live.message=d.ok ? "" : (d.reason || "This action is unavailable on the connected phone.")
            }
        }
    }
    Timer {id:restart;interval:2000;onTriggered:worker.running=true}
}
