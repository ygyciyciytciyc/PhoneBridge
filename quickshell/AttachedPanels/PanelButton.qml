import QtQuick
import QtQuick.Controls
import qs.StatusbarApp.BarTheme

Rectangle {
    id: b
    required property string glyph
    required property string label
    property int size: 33
    property bool prominent: false
    property bool selected: false
    signal clicked()
    implicitWidth: size
    implicitHeight: size
    radius: size / 2
    color: prominent ? (hover.containsMouse ? "#dac9ff" : "#bda3fb")
        : (hover.containsMouse || selected ? "#4c4362" : "#313145")
    opacity: enabled ? 1 : (prominent ? .74 : .55)
    border.width: activeFocus ? 1 : 0
    border.color: Theme.primary
    activeFocusOnTab: enabled
    Keys.onSpacePressed: clicked()
    Keys.onReturnPressed: clicked()
    Accessible.role: Accessible.Button
    Accessible.name: label
    Accessible.onPressAction: if (enabled) clicked()
    ToolTip.visible: hover.containsMouse
    ToolTip.delay: 550
    ToolTip.text: label
    Text {
        anchors.centerIn: parent
        color: b.prominent ? Theme.background : (b.selected ? Theme.primary : Theme.on_background)
        text: b.glyph
        font.family: "FiraCode Nerd Font"
        font.pixelSize: b.prominent ? 26 : 17
    }
    MouseArea {
        id: hover
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: b.clicked()
    }
}
