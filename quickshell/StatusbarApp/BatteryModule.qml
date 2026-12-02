import QtQuick
import qs.StatusbarApp.BarTheme
import qs.AttachedPanels

Item {
    id: battery
    readonly property int displayPercent: 87
    property bool focused: false
    function activate(): void { PanelState.toggle("phone-companion") }
    implicitWidth: row.implicitWidth + 4
    implicitHeight: 32
    Accessible.role: Accessible.Button
    Accessible.name: "Battery, " + displayPercent + "%. Phone companion"
    Accessible.onPressAction: activate()

    Rectangle {
        anchors.fill: parent; radius: 8
        color: hit.containsMouse || ["phone-companion", "call-picker"].includes(PanelState.current) ? Theme.hover : "transparent"
        border.width: battery.focused ? 1 : 0; border.color: Theme.primary
    }

    Row {
        id: row
        anchors.centerIn: parent
        spacing: 5
        Item {
            anchors.verticalCenter: parent.verticalCenter
            width: 20
            height: 12
            Rectangle {
                id: shell
                width: 17
                height: 12
                radius: 2.5
                color: "#222d32"
                border.width: 1
                border.color: "#d0d6df"
                Rectangle {
                    x: 2
                    y: 2
                    width: Math.round((shell.width - 4) * battery.displayPercent / 100)
                    height: shell.height - 4
                    radius: 1
                    gradient: Gradient {
                        GradientStop { position: 0; color: "#a5e8a9" }
                        GradientStop { position: 1; color: "#68c58b" }
                    }
                }
            }
            Rectangle {
                x: 18; y: 4
                width: 1.5; height: 4
                radius: .75; color: "#b1bac8"
            }
        }
        Text {
            anchors.verticalCenter: parent.verticalCenter
            text: battery.displayPercent + "%"
            color: Theme.on_background
            font.family: Theme.fontFamily
            font.pixelSize: 14
            font.weight: Font.DemiBold
            font.features: { "tnum": 1 }
        }
    }
    MouseArea {
        id: hit
        anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor
        onClicked: battery.activate()
    }
}
