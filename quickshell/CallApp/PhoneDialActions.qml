import QtQuick
import QtQuick.Layouts

RowLayout {
    id: row
    required property string prefix
    property bool compact: false
    signal dial(string mode)
    spacing: 7
    CallButton {
        Layout.fillWidth: true; Layout.preferredWidth: 1
        implicitHeight: row.compact ? 32 : 39; fill: "#237952"; iconInk: "#effff5"
        symbol: "phone"; text: "Call"; objectName: row.prefix + "-voice"
        onClicked: row.dial("voice")
    }
    CallButton {
        Layout.fillWidth: true; Layout.preferredWidth: 1
        implicitHeight: row.compact ? 32 : 39; fill: "#7251a0"; iconInk: "#f7eeff"
        symbol: "video"; text: row.compact ? "Video" : "Video call"; objectName: row.prefix + "-video"
        onClicked: row.dial("video")
    }
}
