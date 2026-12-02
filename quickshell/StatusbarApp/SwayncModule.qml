import Quickshell
import Quickshell.Io
import qs.AttachedPanels
import QtQuick

// Toggles the SwayNotificationCenter panel. Shows a filled bell while there
// are pending notifications.
BarButton {
    label: "Notifications"
    id: swaync

    property bool hasNotifications: false
    property bool nativeVisible: false
    NotificationJoin {}
    Connections {
        target: PanelState
        function onCurrentChanged(): void {
            if (swaync.nativeVisible && PanelState.current !== "notifications")
                Quickshell.execDetached(["swaync-client", "-cp"])
        }
    }

    iconSrc: hasNotifications
        ? "../shared/icons/bell-filled.svg"
        : "../shared/icons/bell.svg"

    Rectangle {
        visible: swaync.hasNotifications
        anchors.horizontalCenter: parent.horizontalCenter
        anchors.horizontalCenterOffset: 7
        anchors.verticalCenter: parent.verticalCenter
        anchors.verticalCenterOffset: -7
        width: 7
        height: 7
        radius: width / 2
        color: "#78caff"
        border.color: "#2b2c40"
    }

    onClicked: {
        Quickshell.execDetached(["swaync-client", "-t", "-sw"])
    }

    // Live notification count via swaync's waybar subscription, which emits a
    // JSON line (e.g. {"text": "3", ...}) on every add/close event.
    Process {
        id: swayncProc
        command: ["swaync-client", "-s"]
        running: true
        stdout: SplitParser {
            onRead: data => {
                try {
                    const state = JSON.parse(data)
                    swaync.hasNotifications = state.count > 0
                    const changed = swaync.nativeVisible !== state.visible
                    swaync.nativeVisible = state.visible
                    if (changed && state.visible) PanelState.show("notifications")
                    else if (changed) PanelState.dismiss("notifications")
                } catch (e) {
                    // Ignore malformed lines.
                }
            }
        }
    }
}
