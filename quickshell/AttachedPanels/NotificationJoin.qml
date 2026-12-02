import QtQuick
import Quickshell
import Quickshell.Wayland
import Quickshell.Hyprland
import qs.AttachedPanels

PanelWindow {
    id: join
    property bool toastVisible: false
    readonly property bool centerVisible: PanelState.current === "notifications"
    readonly property bool engaged: centerVisible || (toastVisible && PanelState.current === "")
    property real reveal: engaged ? 1 : 0
    Behavior on reveal { NumberAnimation { duration: 130; easing.type: Easing.OutCubic } }
    Connections {
        target: Hyprland
        function onRawEvent(event): void {
            if (event.data !== "swaync-notification-window") return
            if (event.name === "openlayer") join.toastVisible = true
            else if (event.name === "closelayer") join.toastVisible = false
        }
    }
    screen: PanelState.bar?.screen ?? Quickshell.screens[0]
    visible: engaged
    WlrLayershell.namespace: "attached-notification-join"
    WlrLayershell.layer: WlrLayer.Overlay
    exclusionMode: ExclusionMode.Ignore
    anchors.top: true
    margins.top: Math.round(PanelState.railBottom)
    implicitWidth: (centerVisible ? 548 : 440) + 2 * surface.shoulder
    implicitHeight: Math.max(29, 94 - margins.top)
    color: "transparent"
    mask: Region {}
    Item {
        width: parent.width; height: parent.height * join.reveal; clip: true
        PanelSurface { id: surface; width: parent.width; height: join.height; connectorOnly: true }
    }
}
