import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

AbstractButton {
    id: option
    required property string label
    property string note: ""
    property bool selected: false
    implicitHeight: 34; padding: 0; hoverEnabled: true
    Accessible.name: label + (note ? ", " + note : "")
    Accessible.role: Accessible.RadioButton; Accessible.checked: selected
    background: Rectangle {
        radius: 8
        color: option.selected ? "#393048" : option.hovered ? Theme.hover : "transparent"
        border.width: option.visualFocus ? 1 : 0; border.color: Theme.primary
    }
    contentItem: Item {
        RowLayout {
            anchors.fill: parent; anchors.leftMargin: 10; anchors.rightMargin: 10; spacing: 9
            Rectangle {
                implicitWidth: 15; implicitHeight: 15; radius: 8; color: "transparent"
                border.width: 1.5; border.color: option.selected ? Theme.primary : "#918ca5"
                Rectangle { anchors.centerIn: parent; visible: option.selected; width: 7; height: 7; radius: 4; color: Theme.primary }
            }
            PhoneText { Layout.fillWidth: true; text: option.label; font.weight: option.selected ? Font.DemiBold : Font.Normal }
            PhoneText { visible: !!option.note; Layout.maximumWidth: option.width * .42; text: option.note; font.pixelSize: 11; color: Theme.muted }
        }
    }
    HoverHandler { cursorShape: Qt.PointingHandCursor }
}
