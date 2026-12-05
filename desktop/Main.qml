import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import "../quickshell/CallApp" as Phone
import qs.StatusbarApp.BarTheme

Item {
    id: desktopApp
    required property QtObject host
    required property QtObject bridgeWorker
    required property QtObject ringtoneWorker
    required property QtObject voicemailWorker
    required property QtObject media
    required property string stateHome

    Phone.LivePhoneBridge {
        id: bridgeModel
        worker: desktopApp.bridgeWorker
        stateHome: desktopApp.stateHome
        // LivePhoneBridge has applied the complete snapshot when it emits this signal.
        onNoticeListReceived: (entries, announce) => {
            desktopApp.host.updateCalls(calls, connected, bridgeModel.desktop.callsArmed !== false)
            desktopApp.host.updateTransfer(shareState)
            desktopApp.host.updateNotices(entries, announce)
        }
    }
    Phone.PhoneBook { id: directory; live: bridgeModel }
    Phone.VoicemailStore { id: greetings; book: directory; worker: desktopApp.voicemailWorker }
    Phone.CallSession { id: simulation; book: directory; voicemailStore: greetings }
    Phone.BridgeCallCard {
        id: carrier
        live: bridgeModel
        onCallIdChanged: main.paintedCall = ""
    }
    Phone.RingtoneAudio {
        id: ringtone
        session: simulation; live: bridgeModel; book: directory
        worker: desktopApp.ringtoneWorker; media: desktopApp.media
    }

    readonly property var previewRow: {
        if (carrier.hasCard || !simulation.hasCard) return {}
        const pending = simulation.incoming || simulation.outgoing || simulation.received
        const party = simulation.mailbox?.party || (pending ? simulation.temporaryParty : simulation.liveParty)
        let state = "ACTIVE", caps = ["hangup"]
        if (simulation.incoming) {
            state = "INCOMING"
            caps = simulation.inCall ? ["reject"] : ["answer", "reject"]
        } else if (simulation.outgoing) state = "DIALING"
        else if (simulation.received) caps = ["video.accept", "video.reject"]
        else if (simulation.temporaryKey === "request-sent") caps = ["cancel-request"]
        else if (simulation.mailbox) state = "VOICEMAIL"
        return {state, capabilities: caps, contactName: party.name, number: party.number,
                videoState: simulation.temporaryKey.endsWith("video") ? "video" : simulation.liveMode,
                videoRequestedAt: simulation.temporaryKey === "request-sent" ? 1 : 0}
    }
    onPreviewRowChanged: Qt.callLater(syncPreview)
    function syncPreview() { host.updatePreview(previewRow) }

    function openPage(page) {
        if (page === "remote") { host.openRemote(); return }
        main.previews = false
        main.callPage = page === "call" || (!page && (carrier.hasCard || simulation.hasCard))
        if (page && !main.callPage) companion.page = page
        if (main.visibility === Window.Minimized) main.showNormal()
        else main.show()
        main.raise()
        main.requestActivate()
    }
    function callAction(id, action) {
        const call = bridgeModel.connected && bridgeModel.calls.find(c => c.id === id)
        if (action === "default") {
            if (call) bridgeModel.selectedId = id
            openPage(call ? "call" : "recents")
        } else if (call && bridgeModel.desktop.callsArmed !== false && !call.protected && (call.capabilities || []).includes(action)) {
            const payload = {callId: id}
            if (action === "answer") payload.receiveVideo = call.videoState === "video" && call.capabilities.includes("answer.video")
            bridgeModel.action("call." + action, payload)
        }
    }
    function previewAction(action) {
        if (action === "default") { openPage("call"); return }
        if (!previewRow.capabilities?.includes(action)) return
        if (action === "answer") simulation.answer()
        else if (action === "video.accept" || action === "video.reject") simulation.respondToUpgrade(action === "video.accept")
        else if (simulation.temporaryKey) simulation.clearTemporary()
        else if (simulation.mailbox) simulation.hangUpVoicemail()
        else simulation.endCall()
    }
    Connections {
        target: desktopApp.host
        function onOpenRequested(page) { desktopApp.openPage(page) }
        function onNotificationAction(kind, id, action) {
            if (kind === "call") desktopApp.callAction(id, action)
            else if (kind === "preview") desktopApp.previewAction(action)
            else if (kind === "phone") desktopApp.openPage("messages")
            else if (kind === "reminder" && companion.due?.id === id) desktopApp.openPage("quick")
            else if (kind === "transfer") {
                if (action === "default") desktopApp.openPage("sharing")
                else if (action === "cancel" && bridgeModel.shareState.phase === "Sending" && bridgeModel.shareState.canCancel)
                    bridgeModel.send({op: "files.cancelSend"})
            }
        }
    }

    ApplicationWindow {
        id: main
        objectName: "companion-window"
        title: "PhoneBridge"
        color: Theme.background
        palette.window: Theme.background
        palette.base: Theme.surface_container
        palette.text: Theme.on_background
        palette.windowText: Theme.on_background
        palette.button: Theme.surface_container_high
        palette.buttonText: Theme.on_background
        palette.highlight: Theme.primary
        palette.highlightedText: Theme.on_primary
        width: 900; height: 610
        minimumWidth: 430; minimumHeight: 420
        property bool previews: false
        property bool callPage: false
        property string paintedCall: ""
        onCallPageChanged: paintedCall = ""
        onVisibilityChanged: if (!visible || visibility === Window.Minimized) paintedCall = ""
        onFrameSwapped: if (callPage && desktopApp.host.exposed(main)) paintedCall = carrier.callId
        // Keep the widget subscription alive when the user closes the main window.
        onClosing: event => { event.accepted = false; hide() }
        menuBar: MenuBar {
            background: Rectangle { color: Theme.surface_container }
            Menu {
                title: "&PhoneBridge"
                Action { text: "Sharing"; onTriggered: desktopApp.openPage("sharing") }
                Action { text: "Remote control"; onTriggered: desktopApp.host.openRemote() }
                Action { text: "Show call"; enabled: carrier.hasCard || simulation.hasCard; onTriggered: desktopApp.openPage("call") }
                MenuSeparator {}
                Action { text: "Quit PhoneBridge"; shortcut: StandardKey.Quit; onTriggered: Qt.quit() }
            }
        }
        Phone.CompanionView {
            id: companion
            anchors.fill: parent; anchors.margins: 16
            visible: !main.previews && !main.callPage
            session: simulation; book: directory; sound: ringtone; live: bridgeModel
            isOpen: visible && main.visible && main.visibility !== Window.Minimized
            panelBusy: main.visible && main.visibility !== Window.Minimized
            onOpenRequested: if (due) desktopApp.host.updateReminder(due.id, due.name || due.number)
            onDueChanged: if (!due || due.id !== shownReminder) desktopApp.host.updateReminder("", "")
            onCloseRequested: main.hide()
            onBackupsRequested: desktopApp.host.openBackups()
            onRemoteRequested: desktopApp.host.openRemote()
            onPreviewsRequested: main.previews = true
            onDialRequested: (mode, party) => bridgeModel.dial(mode,party,directory.key(party.number))
            onRingRequested: party => { if (!carrier.hasCard && !simulation.hasCard) simulation.play("incoming-voice", party) }
        }
        Phone.CallPickerView {
            anchors.centerIn: parent
            width: Math.min(440, parent.width - 32); height: 290
            visible: main.previews
            session: simulation
            onBackRequested: main.previews = false
            onCloseRequested: main.previews = false
            onChosen: key => { if (!carrier.hasCard && simulation.play(key)) main.previews = false }
        }
        ColumnLayout {
            anchors.fill: parent; anchors.margins: 16
            visible: main.callPage
            Button { text: "Back to companion"; onClicked: main.callPage = false }
            ScrollView {
                id: callScroll
                Layout.fillWidth: true; Layout.fillHeight: true
                contentWidth: availableWidth
                ColumnLayout {
                    width: callScroll.availableWidth
                    Phone.CallCardView {
                        id: callView
                        Layout.alignment: Qt.AlignHCenter
                        Layout.preferredWidth: Math.min(440, callScroll.availableWidth)
                        visible: session.hasCard
                        bridge: carrier; preview: simulation
                        isOpen: main.callPage && main.visible && main.visibility !== Window.Minimized
                        // Only a call actually drawn in the user's open window can
                        // confirm handset handoff. The shell can defer or hide a banner.
                        presentable: isOpen && main.active && !!carrier.callId && main.paintedCall === carrier.callId && desktopApp.host.exposed(main)
                    }
                    Label { visible: !callView.session.hasCard; Layout.alignment: Qt.AlignHCenter; text: "No active call" }
                }
            }
        }
    }
}
