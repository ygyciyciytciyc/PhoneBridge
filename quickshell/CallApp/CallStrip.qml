import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

RowLayout {
    id: strip
    required property var session
    readonly property bool carrier: session instanceof BridgeCallCard
    signal expandRequested()
    spacing: 8
    Rectangle {
        implicitWidth: 29; implicitHeight: 29; radius: 10; color: "#293e3b"
        CallIcon { anchors.centerIn: parent; width: 15; height: width; symbol: strip.session.liveMode === "video" ? "video" : "phone"; ink: "#7fe0af" }
    }
    ColumnLayout {
        Layout.fillWidth: true; Layout.minimumWidth: 0; Layout.preferredWidth: 1; spacing: 0
        Text { Layout.fillWidth: true; elide: Text.ElideRight; textFormat: Text.PlainText; text: strip.session.contact; color: Theme.on_background; font.family: Theme.fontFamily; font.weight: Font.DemiBold; font.pixelSize: 13 }
        Text { text: (strip.session.liveMode === "video" ? "Video" : "Voice") + " · " + strip.session.elapsed; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 11; font.features: {"tnum":1} }
    }
    CallButton { implicitWidth: 29; implicitHeight: 29; symbol: "expand"; accessibleLabel: "Expand live call"; onClicked: strip.expandRequested() }
    CallButton { implicitHeight: 29; symbol: "end"; text: "End call"; fill: "#943344"; objectName: "end-compact"; enabled: !strip.carrier || strip.session.has("hangup"); onClicked: strip.session.endCall() }
}
