import QtQuick
import QtQuick.Layouts
import qs.AttachedPanels
import qs.StatusbarApp.BarTheme

AttachedPanel {
    id: picker
    required property CallSession session
    signal chosen(string key)
    panelKey: "call-picker"
    bodyWidth: 450; bodyHeight: 318
    ColumnLayout {
        anchors.fill: parent; spacing: 9
        RowLayout {
            Layout.fillWidth: true; spacing: 11
            Rectangle {
                implicitWidth: 41; implicitHeight: 41; radius: 13; color: "#40394f"
                CallIcon { anchors.centerIn: parent; symbol: "phone"; ink: Theme.primary; width: 22; height: width }
            }
            ColumnLayout {
                spacing: 1
                Text { text: "Call previews"; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 21; font.weight: Font.DemiBold }
                Text { text: picker.session.device; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 12 }
            }
            Item { Layout.fillWidth: true }
            CallButton { symbol: "device"; accessibleLabel: "Back to phone companion"; objectName: "back-to-companion"; implicitWidth: 30; implicitHeight: 30; onClicked: PanelState.show("phone-companion") }
            CallButton { symbol: "close"; accessibleLabel: "Close call previews"; implicitWidth: 30; implicitHeight: 30; onClicked: picker.close() }
        }
        Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: "#474459" }
        Repeater {
            model: picker.session.groups
            delegate: RowLayout {
                id: row
                required property var modelData
                Layout.fillWidth: true; Layout.preferredHeight: 35; spacing: 7
                Text {
                    Layout.fillWidth: true; text: row.modelData.title
                    font.family: Theme.fontFamily; font.pixelSize: 14; font.weight: Font.Medium; color: Theme.on_background
                }
                Repeater {
                    model: row.modelData.options
                    delegate: CallButton {
                        required property string modelData
                        required property int index
                        objectName: "play-" + modelData
                        enabled: !(picker.session.mailbox && modelData.startsWith("outgoing-"))
                        Layout.preferredWidth: 100; Layout.fillHeight: true
                        text: row.modelData.labels[index]
                        accessibleLabel: row.modelData.title + ", " + text
                        symbol: modelData.startsWith("request-") ? (index ? "sent" : "received") : (index ? "video" : "phone")
                        iconInk: modelData.startsWith("request-") || modelData.endsWith("video") ? "#caabff"
                               : modelData.startsWith("outgoing") ? "#89bdff" : "#7bdcb1"
                        onClicked: picker.chosen(modelData)
                    }
                }
            }
        }
        Text {
            Layout.fillWidth: true; text: "Unanswered outgoing calls reach voicemail after 10 seconds. Hang up to finish."
            color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 11; wrapMode: Text.Wrap
        }
    }
}
