import QtQuick
import QtQuick.Controls
import qs.StatusbarApp.BarTheme

TextField {
    id: field
    property string symbol: ""
    implicitHeight: 36
    leftPadding: symbol ? 34 : 12; rightPadding: 12
    topPadding: 0; bottomPadding: 0
    verticalAlignment: TextInput.AlignVCenter
    color: Theme.on_background; placeholderTextColor: "#a6a4bb"
    selectedTextColor: "#ffffff"; selectionColor: "#645180"
    font.family: Theme.fontFamily; font.pixelSize: 14
    selectByMouse: true
    Accessible.name: placeholderText
    background: Rectangle {
        color: "#202032"; radius: 10
        border.color: field.activeFocus ? Theme.primary : "#504d65"
        CallIcon { visible: !!field.symbol; anchors.left: parent.left; anchors.leftMargin: 10; anchors.verticalCenter: parent.verticalCenter; width: 15; height: width; symbol: field.symbol; ink: Theme.muted }
    }
}
