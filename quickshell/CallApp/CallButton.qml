import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

AbstractButton {
    id: button
    property string symbol: ""
    property string accessibleLabel: text
    property color fill: Theme.surface_container_high
    property color ink: Theme.on_background
    property color iconInk: ink
    property bool active: false
    property bool vertical: false
    property int iconSize: 17
    implicitHeight: vertical ? 56 : 36
    implicitWidth: vertical ? 55 : Math.max(32, contents.implicitWidth + 18)
    padding: 0
    opacity: enabled ? 1 : .45
    hoverEnabled: true
    focusPolicy: Qt.StrongFocus
    Accessible.name: accessibleLabel
    background: Rectangle {
        radius: button.vertical ? 12 : 10
        color: button.down ? Qt.darker(button.fill, 1.18) : button.hovered ? Qt.lighter(button.fill, 1.18) : button.fill
        border.width: button.visualFocus || button.active ? 1 : 0
        border.color: button.visualFocus ? Theme.primary : Qt.alpha(button.iconInk, .65)
        Behavior on color { ColorAnimation { duration: 95 } }
    }
    contentItem: Item {
        id: contents
        implicitWidth: button.vertical ? Math.max(glyph.implicitWidth, caption.implicitWidth)
                    : (button.symbol ? button.iconSize : 0) + (button.symbol && button.text ? 7 : 0) + caption.implicitWidth
        Item {
            anchors.centerIn: parent
            width: contents.implicitWidth
            height: button.vertical ? 39 : Math.max(button.iconSize, caption.implicitHeight)
            CallIcon {
                id: glyph; visible: button.symbol !== ""; symbol: button.symbol
                width: button.iconSize; height: width; ink: button.iconInk
                x: button.vertical ? (parent.width-width)/2 : 0
                y: button.vertical ? 0 : (parent.height-height)/2
            }
            Text {
                id: caption; text: button.text; color: button.ink
                x: button.vertical ? (parent.width-width)/2 : (button.symbol && button.text ? button.iconSize+7 : 0)
                y: button.vertical ? parent.height-height : (parent.height-height)/2
                font.family: Theme.fontFamily; font.pixelSize: button.vertical ? 11 : 13; font.weight: Font.Medium
            }
        }
    }
    HoverHandler { cursorShape: button.enabled ? Qt.PointingHandCursor : Qt.ArrowCursor }
}
