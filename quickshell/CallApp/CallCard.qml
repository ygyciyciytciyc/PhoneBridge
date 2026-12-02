import QtQuick
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import Quickshell.Wayland
import qs.AttachedPanels
import qs.StatusbarApp.BarTheme

AttachedPanel {
    id: card
    required property CallSession preview
    required property BridgeCallCard bridge
    readonly property bool carrier: bridge.hasCard
    readonly property var session: carrier ? bridge : preview
    panelKey: "call-preview"
    managedFocus: false
    isOpen: session.hasCard && (PanelState.bar?.barEnabled ?? true)
    WlrLayershell.keyboardFocus: WlrKeyboardFocus.OnDemand
    readonly property var peer: PanelState.topPanel?.panelKey === PanelState.current ? PanelState.topPanel : null
    readonly property bool nativeCenter: PanelState.current === "notifications"
    // SwayNC maps a full-screen input surface. Map the compact controls above it
    // after it opens so the transparent part of its window cannot eat End call.
    property bool raisingOverCenter: false
    visible: !raisingOverCenter && (isOpen || reveal > .001)
    onNativeCenterChanged: {
        raisingOverCenter = nativeCenter && isOpen
        if (raisingOverCenter) raiseOverCenter.restart()
        else raiseOverCenter.stop()
    }
    Timer { id: raiseOverCenter; interval: 60; onTriggered: card.raisingOverCenter = false }
    readonly property bool stacked: !!peer || nativeCenter
    readonly property bool temp: session.temporaryKey !== ""
    readonly property bool fullMail: !!session.mailbox && !temp && !stacked
    readonly property bool fullLive: session.inCall && !session.mailbox && !temp && !session.minimized && !stacked
    readonly property bool stripVisible: session.inCall && !fullLive
    readonly property color accent: {
        if (session.temporaryKey.endsWith("video") || session.temporaryKey.startsWith("request")) return "#c39afa"
        return session.outgoing ? "#8ab8ff" : "#6adea6"
    }
    readonly property string title: {
        if (session.outgoing) return "Calling " + session.temporaryContact + "…"
        if (session.temporaryKey === "request-sent") return "Requesting video…"
        return session.temporaryContact
    }
    readonly property string detail: {
        if (session.incoming) return session.temporaryKey.endsWith("video") ? "Incoming video call" : "Incoming voice call"
        if (session.outgoing) return session.temporaryKey.endsWith("video") ? "Starting video call…" : "Starting voice call…"
        return session.received ? "Wants to switch to a video call" : "Waiting for " + session.temporaryContact + " to accept…"
    }
    // Keep an active call visible below other centered widgets, including the native notification center.
    FileView {
        id: notificationConfig
        path: (Quickshell.env("XDG_CONFIG_HOME") || Quickshell.env("HOME") + "/.config") + "/swaync/config.json"
        printErrors: false; watchChanges: true; onFileChanged: reload()
    }
    readonly property real nativeFooter: {
        let config = {}
        try { config = JSON.parse(notificationConfig.text() || "{}") } catch (e) {}
        const height = Number(config["control-center-height"] || 600)
        const topMargin = Number(config["control-center-margin-top"] ?? 17)
        return PanelState.railBottom + PanelState.clockDrop + topMargin + height + 20
    }
    bodyWidth: !temp && !fullMail && stripVisible && !session.mailbox ? 324 : 394
    bodyHeight: Math.ceil(flow.implicitHeight + (clockNotch ? PanelState.clockDrop + 10 : 10) + 17)
    Behavior on bodyHeight { NumberAnimation { duration: 180; easing.type: Easing.OutCubic } }
    clockNotch: !stacked
    margins.top: {
        const rail = PanelState.railBottom
        const foot = peer ? peer.margins.top + (peer.height - 7) * peer.reveal : nativeCenter ? nativeFooter : rail
        return Math.round(Math.max(rail, Math.min(foot, (screen?.height ?? 1080) - bodyHeight - 8)))
    }
    Binding { target: PanelState; property: "callCard"; value: card }
    function expandLive(): void {
        if (PanelState.current) PanelState.dismiss(PanelState.current)
        if (!carrier) session.clearTemporary()
        if (session.minimized) session.fold()
    }
    property real entry: 1
    NumberAnimation { id: enter; target: card; property: "entry"; from: 0; to: 1; duration: 210; easing.type: Easing.OutCubic }
    Connections { target: card.session; function onSerialChanged(): void { enter.restart() } }

    property string waiting: ""
    function confirmVisible(id) {
        if (carrier && bridge.incoming && bridge.callId === id && visible && isOpen && reveal > .05) {
            bridge.live.send({op:"presented",payload:{callId:id}})
            waiting=""
        }
    }
    Connections { target: card.bridge.live; function onPresentationRequested(callId) {
        card.waiting=callId; card.confirmVisible(callId)
        if (card.waiting) paintCheck.restart()
    }}
    Timer { id: paintCheck; interval: 45; repeat: true; running: !!card.waiting
        onTriggered: { if (!card.carrier || card.bridge.callId !== card.waiting) card.waiting=""; else card.confirmVisible(card.waiting) }
    }

    ColumnLayout {
        id: flow
        anchors.left: parent.left; anchors.right: parent.right; anchors.top: parent.top
        spacing: 10
        opacity: .35 + .65*card.entry
        transform: Translate { y: -7 * (1-card.entry) }
        RowLayout {
            Layout.fillWidth: true; visible: card.temp || card.fullLive || card.fullMail; spacing: 7
            CallIcon { symbol: "device"; ink: Theme.muted; Layout.preferredWidth: 14; Layout.preferredHeight: 16 }
            Text { Layout.fillWidth: true; text: card.session.device; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 12 }
            Text { visible: card.temp; text: "now"; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 11 }
            CallButton { visible: card.fullLive; implicitWidth: 27; implicitHeight: 24; symbol: "minus"; accessibleLabel: "Minimize live call"; onClicked: card.session.fold() }
        }
        RowLayout {
            Layout.fillWidth: true; visible: card.temp; spacing: 12
            CallAvatar { Layout.preferredWidth: 45; Layout.preferredHeight: 45 }
            ColumnLayout {
                Layout.fillWidth: true; spacing: 2
                Text { Layout.fillWidth: true; textFormat: Text.PlainText; text: card.title; color: Theme.on_background; elide: Text.ElideRight; font.family: Theme.fontFamily; font.pixelSize: 18; font.weight: Font.DemiBold }
                Text { Layout.fillWidth: true; textFormat: Text.PlainText; text: card.detail + (card.session.temporaryParty.name && card.session.temporaryParty.number && (card.session.outgoing || card.session.incoming) ? " · " + card.session.temporaryParty.number : ""); color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 13; wrapMode: Text.Wrap }
            }
            CallMotion { kind: card.session.temporaryKey; accent: card.accent; animate: card.isOpen }
        }
        RowLayout {
            Layout.fillWidth: true; spacing: 7; visible: card.temp
            CallButton {
                enabled: card.carrier ? card.bridge.has(card.bridge.received ? "video.accept" : "answer") : !(card.session.incoming && card.session.inCall)
                visible: card.session.incoming || card.session.received
                Layout.fillWidth: true; Layout.preferredWidth: 1
                symbol: card.session.temporaryKey === "incoming-voice" ? "phone" : "video"
                text: card.session.received ? "Switch to video" : "Answer"; fill: "#247b58"; objectName: "answer"
                onClicked: card.session.received ? card.session.respondToUpgrade(true) : card.session.answer()
            }
            CallButton {
                Layout.fillWidth: true; Layout.preferredWidth: 1
                symbol: card.session.incoming || card.session.outgoing ? "end" : card.session.received ? "phone" : "close"
                text: card.session.incoming ? "Decline" : card.session.received ? "Keep voice" : card.session.outgoing ? "Cancel" : card.carrier && card.bridge.waitingForVideo ? "Hide request" : "Cancel request"
                enabled: !card.carrier || card.bridge.waitingForVideo || card.bridge.has(card.bridge.received ? "video.reject" : card.bridge.incoming ? "reject" : "hangup")
                fill: card.session.incoming ? "#a73549" : Theme.surface_container_high; objectName: "secondary-action"
                onClicked: card.session.received ? card.session.respondToUpgrade(false) : card.session.clearTemporary()
            }
            CallButton {
                visible: card.session.incoming || card.session.outgoing; implicitWidth: 34; objectName: "incoming-more"
                symbol: card.session.voicemailMenu ? "up" : "down"; accessibleLabel: "Call options"
                active: card.session.voicemailMenu; onClicked: card.session.toggleOptions()
            }
        }
        IncomingVoicemailMenu {
            Layout.fillWidth: true; session: card.preview
            visible: !card.carrier && card.session.incoming && card.session.voicemailMenu
        }
        CallButton {
            Layout.fillWidth: true; visible: !card.carrier && card.session.outgoing && card.session.voicemailMenu
            text: "Go to voicemail"; symbol: "voicemail"; iconInk: Theme.primary; objectName: "send-to-voicemail"
            onClicked: card.session.reachVoicemail()
        }
        RowLayout {
            visible: card.carrier && card.bridge.voicemailMenu && card.temp; Layout.fillWidth: true
            CallButton { Layout.fillWidth:true; visible:card.bridge.has("answer.video"); text:"Answer with voice"; symbol:"phone"; onClicked:card.bridge.send("answer") }
            CallButton { Layout.fillWidth:true; enabled:card.bridge.has("open"); text:"Open on phone"; symbol:"device"; onClicked:card.bridge.send("open") }
        }
        Repeater {
            model:card.carrier && card.bridge.live.calls.length>1 ? card.bridge.live.calls : []
            delegate:CallButton {required property var modelData; Layout.fillWidth:true; text:modelData.contactName || modelData.number || modelData.state; onClicked:card.bridge.live.selectedId=modelData.id}
        }
        Rectangle {
            visible: card.temp
            Layout.fillWidth: true; implicitHeight: 2; radius: 1; color: "#414052"
            Rectangle {
                height: parent.height; radius: 1; color: card.accent
                width: card.carrier ? parent.width : parent.width * Math.max(0, Math.min(1, (card.session.deadline-card.session.now)/card.session.timeoutMs))
                Behavior on width { enabled: card.isOpen && card.temp; NumberAnimation { duration: 160 } }
            }
        }
        PhoneText { visible:card.carrier && !!card.bridge.live.message; text:card.bridge.live.message; color:Theme.muted; Layout.fillWidth:true }
        VoicemailCall { Layout.fillWidth: true; visible: !card.carrier && !!card.preview.mailbox; session: card.preview; compact: !card.fullMail }
        LiveCall { Layout.fillWidth: true; visible: card.fullLive; session: card.session; playing: card.isOpen && card.fullLive }
        CallStrip { Layout.fillWidth: true; visible: card.stripVisible; session: card.session; onExpandRequested: card.expandLive() }
    }
}
