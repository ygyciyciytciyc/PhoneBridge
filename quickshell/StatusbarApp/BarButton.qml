import QtQuick
import QtQuick.Controls
import QtQuick.Effects
import qs.StatusbarApp.BarTheme
import qs.AttachedPanels

Rectangle {
    id: btn
    property string iconSrc: ""
    property bool colorize: true
    property bool focused: false
    property string label: ""
    property int iconSize: 19
    signal clicked()
    function activate(): void { clicked() }

    readonly property bool active: mouse.containsMouse || focused
    implicitWidth: 29
    implicitHeight: 32
    radius: 10
    color: active ? Theme.hover : "transparent"
    border.width: focused ? 1 : 0
    border.color: Theme.primary
    Behavior on color { ColorAnimation { duration: 130 } }
    Accessible.role: Accessible.Button
    Accessible.name: label
    Accessible.onPressAction: activate()
    ToolTip.visible: label.length > 0 && mouse.containsMouse && PanelState.current === ""
    ToolTip.text: label
    ToolTip.delay: 650

    Image {
        anchors.centerIn: parent
        source: btn.iconSrc
        width: btn.iconSize
        height: width
        sourceSize: Qt.size(width * 2, height * 2)
        fillMode: Image.PreserveAspectFit
        layer.enabled: btn.colorize && btn.active
        layer.effect: MultiEffect {
            colorization: 1
            colorizationColor: Theme.primary
        }
    }
    MouseArea {
        id: mouse
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: btn.activate()
    }
}
