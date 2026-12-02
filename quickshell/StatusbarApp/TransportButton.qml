import QtQuick
import QtQuick.Controls
import qs.StatusbarApp.BarTheme

Rectangle {
    id: button
    property bool compact: false
    required property string glyph
    required property string label
    required property bool available
    property bool mainControl: false
    property bool highlighted: false
    signal pressed()
    implicitWidth: mainControl ? 31 : (button.compact ? 21 : 24)
    implicitHeight: mainControl ? 31 : 28
    radius: implicitHeight / 2
    color: mainControl ? (target.containsMouse ? "#dfcaff" : "#bda5f2")
        : target.containsMouse ? Theme.hover : "transparent"
    opacity: available ? 1 : (mainControl ? .69 : .48)
    Text {
        anchors.centerIn: parent
        text: button.glyph
        font.family: "FiraCode Nerd Font"
        font.pixelSize: button.mainControl ? 20 : 16
        color: button.mainControl ? "#252339" : (button.highlighted ? Theme.primary : Theme.on_background)
    }
    Accessible.role: Accessible.Button
    Accessible.name: label
    Accessible.onPressAction: if (available) pressed()
    ToolTip.visible: target.containsMouse
    ToolTip.text: label
    ToolTip.delay: 650
    MouseArea {
        id: target
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: button.available ? Qt.PointingHandCursor : Qt.ArrowCursor
        onClicked: if (button.available) button.pressed()
    }
}
