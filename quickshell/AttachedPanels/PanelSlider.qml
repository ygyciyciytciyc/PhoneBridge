import QtQuick
import QtQuick.Controls
import qs.StatusbarApp.BarTheme

Slider {
    id: control
    implicitHeight: 24
    leftPadding: 5; rightPadding: 5
    opacity: enabled ? 1 : .55
    background: Rectangle {
        x: control.leftPadding
        y: (control.height - height) / 2
        width: control.availableWidth
        height: 4; radius: 2
        color: "#514b66"
        Rectangle { width: control.visualPosition * parent.width; height: parent.height; radius: 2; color: Theme.primary }
    }
    handle: Rectangle {
        x: control.leftPadding + control.visualPosition * (control.availableWidth - width)
        y: (control.height - height) / 2
        implicitWidth: 10; implicitHeight: 10; radius: 5
        visible: control.enabled
        color: Theme.primary
    }
}
