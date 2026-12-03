import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import "../quickshell/CallApp" as Phone
import qs.StatusbarApp.BarTheme

Item {
    id: desktop
    required property QtObject host
    required property QtObject bridgeWorker
    required property QtObject ringtoneWorker
    required property QtObject voicemailWorker
    required property QtObject media
    required property string stateHome

    Phone.LivePhoneBridge {
        id: bridgeModel
        worker: desktop.bridgeWorker
        stateHome: desktop.stateHome
        onNoticeListReceived: (entries, announce) => desktop.host.updateNotices(entries, announce)
    }
    Phone.PhoneBook { id: directory; live: bridgeModel }
    Phone.VoicemailStore { id: greetings; book: directory; worker: desktop.voicemailWorker }
    Phone.CallSession { id: simulation; book: directory; voicemailStore: greetings }
    Phone.BridgeCallCard { id: carrier; live: bridgeModel }
    Phone.RingtoneAudio {
        id: ringtone
        session: simulation; live: bridgeModel; book: directory
        worker: desktop.ringtoneWorker; media: desktop.media
    }

    function openPage(page) {
        main.previews = false
        if (page) companion.page = page
        if (main.visibility === Window.Minimized) main.showNormal()
        else main.show()
        main.raise()
        main.requestActivate()
    }
    Connections {
        target: desktop.host
        function onOpenRequested(page) { desktop.openPage(page) }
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
        // Keep the widget subscription alive when the user closes the main window.
        onClosing: event => { event.accepted = false; hide() }
        menuBar: MenuBar {
            background: Rectangle { color: Theme.surface_container }
            Menu {
                title: "&PhoneBridge"
                Action { text: "Sharing"; onTriggered: desktop.openPage("sharing") }
                Action { text: "Show call"; enabled: carrier.hasCard || simulation.hasCard; onTriggered: activity.showCard() }
                MenuSeparator {}
                Action { text: "Quit PhoneBridge"; shortcut: StandardKey.Quit; onTriggered: Qt.quit() }
            }
        }
        Phone.CompanionView {
            id: companion
            anchors.fill: parent; anchors.margins: 16
            visible: !main.previews
            session: simulation; book: directory; sound: ringtone; live: bridgeModel
            isOpen: visible && main.visible && main.visibility !== Window.Minimized
            panelBusy: main.visible && main.visibility !== Window.Minimized
            onOpenRequested: desktop.openPage("")
            onCloseRequested: main.hide()
            onPreviewsRequested: main.previews = true
            onDialRequested: (mode, party) => bridgeModel.action("call.dial", {number: directory.key(party.number), video: mode === "video"})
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
    }

    Window {
        id: activity
        objectName: "activity-window"
        title: callView.session.hasCard ? "PhoneBridge · Call" : "PhoneBridge · Transfer"
        transientParent: null
        flags: Qt.Window | Qt.WindowStaysOnTopHint
        color: Theme.background
        width: 396; minimumWidth: 320
        height: Math.ceil(cards.implicitHeight) + 32
        readonly property bool needed: callView.session.hasCard || (fileNotice.showing && !desktop.host.nativeTransfers)
        property string paintedCall: ""
        function showCard() {
            if (visibility === Window.Minimized) showNormal()
            else show()
            raise()
        }
        onNeededChanged: {
            if (needed) showCard()
            else hide()
        }
        onVisibilityChanged: if (!visible || visibility === Window.Minimized) paintedCall = ""
        onFrameSwapped: {
            if (desktop.host.exposed(activity)) paintedCall = carrier.callId
        }
        onClosing: event => {
            event.accepted = false
            fileNotice.showing = false
            if (callView.session.hasCard) showMinimized()
        }
        Connections {
            target: carrier
            function onCallIdChanged() {
                activity.paintedCall = ""
                if (carrier.callId) activity.showCard()
            }
        }
        Connections {
            target: bridgeModel
            function onPresentationRequested(callId) {
                if (carrier.incoming && carrier.callId === callId) activity.showCard()
            }
        }
        ColumnLayout {
            id: cards
            anchors.left: parent.left; anchors.right: parent.right; anchors.top: parent.top
            anchors.margins: 16; spacing: 14
            Phone.CallCardView {
                id: callView
                Layout.fillWidth: true
                visible: session.hasCard
                bridge: carrier; preview: simulation
                isOpen: activity.visible && activity.visibility !== Window.Minimized
                presentable: !!carrier.callId && activity.paintedCall === carrier.callId && desktop.host.exposed(activity)
            }
            Phone.TransferNotice {
                id: fileNotice
                objectName: "transfer-notice"
                Layout.fillWidth: true
                live: bridgeModel
                visible: showing && !desktop.host.nativeTransfers
                readonly property string body: [fileNotice.transfer.message,
                    fileNotice.active && fileNotice.percent >= 0 ? fileNotice.percent + "%" : "",
                    fileNotice.active || fileNotice.complete ? fileNotice.metrics : ""].filter(Boolean).join("\n")
                function updateNotification() {
                    desktop.host.updateTransfer(showing ? heading : "", body, percent, active, canCancel)
                }
                readonly property bool canCancel: phase === "Sending" && fileNotice.transfer.canCancel === true
                onCanCancelChanged: Qt.callLater(updateNotification)
                onHeadingChanged: Qt.callLater(updateNotification)
                onBodyChanged: Qt.callLater(updateNotification)
                onShowingChanged: Qt.callLater(updateNotification)
                Connections {
                    target: desktop.host
                    function onTransferSupportChanged() { Qt.callLater(fileNotice.updateNotification) }
                    function onTransferDismissed() { fileNotice.showing = false }
                    function onCancelTransfer() {
                        if (fileNotice.showing && fileNotice.canCancel) bridgeModel.send({op: "files.cancelSend"})
                    }
                }
                onOpenSharing: desktop.openPage("sharing")
            }
        }
    }
}
