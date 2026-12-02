import QtQuick
import Quickshell
import Quickshell.Wayland
import Quickshell.Hyprland
import qs.AttachedPanels

PanelWindow {
    id: panel
    required property string panelKey
    required property int bodyWidth
    required property int bodyHeight
    property bool fromBottom: false
    property int dockHeight: 50
    property var dockScreen: null
    property bool isOpen: PanelState.current === panelKey
    property bool managedFocus: true
    property bool clockNotch: !fromBottom
    onIsOpenChanged: {
        if (!managedFocus || fromBottom) return
        if (isOpen) PanelState.topPanel = panel
        else if (PanelState.topPanel === panel) PanelState.topPanel = null
    }
    default property alias panelContents: body.data
    function open(): void { PanelState.show(panelKey) }
    function close(): void { PanelState.dismiss(panelKey) }
    function toggle(): void { PanelState.toggle(panelKey) }
    property real reveal: isOpen ? 1 : 0
    Behavior on reveal {
        NumberAnimation { duration: panel.isOpen ? 285 : 175; easing.type: panel.isOpen ? Easing.OutCubic : Easing.InCubic }
    }
    visible: isOpen || ((!managedFocus || PanelState.current === "") && reveal > 0.001)
    color: "transparent"
    screen: (fromBottom ? dockScreen : PanelState.bar?.screen) ?? Quickshell.screens[0]
    WlrLayershell.namespace: "attached-" + panelKey
    WlrLayershell.layer: WlrLayer.Overlay
    exclusionMode: ExclusionMode.Ignore
    anchors.top: !fromBottom
    anchors.bottom: fromBottom
    margins.top: fromBottom ? 0 : Math.round(PanelState.railBottom)
    margins.bottom: fromBottom ? dockHeight : 0
    implicitWidth: Math.min(bodyWidth + surface.shoulder * 2, screen?.width ?? 1920)
    implicitHeight: Math.min(bodyHeight + 7, (screen?.height ?? 1080) - margins.top - margins.bottom - 8)
    mask: Region {
        x: surface.shoulder
        y: panel.fromBottom ? Math.floor(panel.height * (1 - panel.reveal)) : 0
        width: Math.max(0, panel.width - 2*surface.shoulder)
        height: panel.isOpen ? Math.max(0, Math.ceil(panel.height * panel.reveal) - 5) : 0
        Region {
            x: Math.round((panel.width - PanelState.clockWidth)/2) - 12; y: 0
            width: Math.round(PanelState.clockWidth)+24; height: panel.clockNotch ? Math.round(PanelState.clockDrop) : 0
            intersection: Intersection.Subtract
        }
    }
    HyprlandFocusGrab {
        windows: [panel, PanelState.bar, PanelState.callCard !== panel && PanelState.callCard?.visible ? PanelState.callCard : null].filter(w => !!w)
        active: panel.managedFocus && panel.isOpen
        onCleared: if (panel.managedFocus) panel.close()
    }
    Shortcut { sequence: "Escape"; enabled: panel.managedFocus && panel.isOpen; onActivated: panel.close() }
    Item {
        id: viewport
        width: parent.width
        height: Math.max(0, panel.height * panel.reveal)
        y: panel.fromBottom ? panel.height - height : 0
        clip: true
        PanelSurface {
            id: surface
            anchors.fill: parent
            visible: height > 2
            notch: panel.clockNotch
            transform: Scale {
                origin.y: panel.fromBottom ? surface.height / 2 : 0
                yScale: panel.fromBottom ? -1 : 1
            }
        }
        Item {
            id: page
            width: viewport.width; height: panel.height
            y: panel.fromBottom ? viewport.height - height : 0
            FocusScope {
                id: body
                anchors.fill: parent
                anchors.leftMargin: surface.shoulder + 18
                anchors.rightMargin: surface.shoulder + 18
                anchors.topMargin: panel.fromBottom ? 22 : (panel.clockNotch ? Math.ceil(PanelState.clockDrop) + 10 : 10)
                anchors.bottomMargin: panel.fromBottom ? 13 : 22
                opacity: Math.min(1, panel.reveal * 1.4)
                transform: Translate { y: (panel.fromBottom ? 10 : -10) * (1-panel.reveal) }
                enabled: panel.isOpen
                focus: true
            }
        }
    }
}
