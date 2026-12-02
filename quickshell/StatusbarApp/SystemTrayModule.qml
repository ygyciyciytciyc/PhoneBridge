import Quickshell
import Quickshell.Services.SystemTray
import QtQuick
import QtQuick.Controls
import qs.StatusbarApp.BarTheme
import qs.AttachedPanels

Item {
    id: tray
    implicitWidth: 56
    implicitHeight: 34
    property var registeredItems: SystemTray.items.values
    readonly property bool menuOpen: PanelState.current.indexOf("tray-") === 0

    // The two artwork slots exist independently of StatusNotifier registration.
    // Electron may change its numeric suffix when Claude restarts.
    function findOwner(kind, registered): var {
        for (const entry of registered) {
            const id = entry.id || ""
            if (kind === "claude" && /^Claude_status_icon_[0-9]+$/.test(id)) return entry
            if (kind === "bluetooth" && id === "blueman") return entry
        }
        return null
    }

    Row {
        anchors.centerIn: parent
        spacing: 2
        Repeater {
            model: ["claude", "bluetooth"]
            delegate: Rectangle {
                id: slot
                required property string modelData
                readonly property bool claude: modelData === "claude"
                readonly property string label: claude ? "Claude" : "Bluetooth"
                readonly property var ownerItem: tray.findOwner(modelData, tray.registeredItems)
                width: 27
                height: 32
                radius: 9
                color: mouse.containsMouse && ownerItem ? Theme.hover : "transparent"
                Accessible.role: ownerItem ? Accessible.Button : Accessible.Graphic
                Accessible.name: label
                Accessible.onPressAction: activate(false)
                ToolTip.visible: !!ownerItem && mouse.containsMouse && PanelState.current === ""
                ToolTip.text: label
                ToolTip.delay: 650

                function activate(contextMenu): void {
                    if (!ownerItem) return
                    if (!contextMenu && !ownerItem.onlyMenu) ownerItem.activate()
                    else if (ownerItem.hasMenu) trayMenu.toggle()
                }
                Image {
                    anchors.centerIn: parent
                    source: slot.claude ? "art/claude-tray.png" : "art/bluetooth.svg"
                    width: slot.claude ? 22 : 19
                    height: width
                    sourceSize: Qt.size(64, 64)
                    fillMode: Image.PreserveAspectFit
                }
                MouseArea {
                    id: mouse
                    anchors.fill: parent
                    enabled: !!slot.ownerItem
                    hoverEnabled: true
                    cursorShape: slot.ownerItem ? Qt.PointingHandCursor : Qt.ArrowCursor
                    acceptedButtons: Qt.LeftButton | Qt.RightButton
                    onClicked: event => slot.activate(event.button === Qt.RightButton)
                }
                onOwnerItemChanged: if (!ownerItem) PanelState.dismiss("tray-" + modelData)
                AttachedPanel {
                    id: trayMenu
                    panelKey: "tray-" + slot.modelData
                    bodyWidth: 350; bodyHeight: 360
                    Loader {
                        anchors.fill: parent
                        active: trayMenu.isOpen && !!slot.ownerItem
                        sourceComponent: TrayMenuLevel {
                            heading: slot.label
                            handle: slot.ownerItem?.menu ?? null
                            onFinished: trayMenu.close()
                        }
                        onLoaded: item.forceActiveFocus()
                    }
                }
            }
        }
    }
}
