import QtQuick
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import Quickshell.Wayland
import qs.AttachedPanels

AttachedPanel {
    id: card
    required property CallSession preview
    required property BridgeCallCard bridge
    signal openSharing()
    panelKey: "call-preview"
    managedFocus: false
    isOpen: (callView.session.hasCard || transfer.showing) && (PanelState.bar?.barEnabled ?? true)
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
    bodyWidth: transfer.showing ? 394 : callView.implicitWidth
    bodyHeight: Math.ceil(cards.implicitHeight + (clockNotch ? PanelState.clockDrop + 10 : 10) + 17)
    Behavior on bodyHeight { NumberAnimation { duration: 180; easing.type: Easing.OutCubic } }
    clockNotch: !stacked
    margins.top: {
        const rail = PanelState.railBottom
        const foot = peer ? peer.margins.top + (peer.height - 7) * peer.reveal : nativeCenter ? nativeFooter : rail
        return Math.round(Math.max(rail, Math.min(foot, (screen?.height ?? 1080) - bodyHeight - 8)))
    }
    Binding { target: PanelState; property: "callCard"; value: card }

    ColumnLayout {
        id: cards
        anchors.left: parent.left
        anchors.right: parent.right
        anchors.top: parent.top
        spacing: 10
        CallCardView {
            id: callView
            Layout.fillWidth: true
            visible: session.hasCard
            preview: card.preview
            bridge: card.bridge
            stacked: card.stacked
            isOpen: card.isOpen
            presentable: card.visible && card.reveal > .05
            onExpandRequested: if (PanelState.current) PanelState.dismiss(PanelState.current)
        }
        TransferNotice {
            id: transfer
            Layout.fillWidth: true
            live: card.bridge.live
            onOpenSharing: card.openSharing()
        }
    }
}
