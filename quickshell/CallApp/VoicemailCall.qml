import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    required property CallSession session
    required property bool compact
    readonly property var mail: session.mailbox
    readonly property var party: mail?.party
    spacing: 10
    RowLayout {
        Layout.fillWidth: true; spacing: 12
        Rectangle {
            implicitWidth: view.compact ? 31 : 48; implicitHeight: implicitWidth; radius: width*.32
            color: "#44365e"; border.color: "#67567e"
            CallIcon { anchors.centerIn: parent; width: parent.width*.58; height: width; symbol: "voicemail"; ink: "#d9b8ff" }
        }
        ColumnLayout {
            Layout.fillWidth: true; spacing: 2
            Text { text: "Voicemail"; font.family: Theme.fontFamily; font.weight: Font.DemiBold; font.pixelSize: view.compact ? 14 : 19; color: Theme.on_background }
            Text {
                Layout.fillWidth: true; elide: Text.ElideRight
                textFormat: Text.PlainText; text: view.party ? [view.party.name,view.party.number].filter(Boolean).join(" · ") : ""
                font.family: Theme.fontFamily; font.pixelSize: 13; color: Theme.muted
            }
        }
        Text { text: view.session.clock(view.mail?.start); color: Theme.primary; font.family: Theme.fontFamily; font.pixelSize: 13; font.features: {"tnum":1} }
        CallButton {
            visible: view.compact; implicitHeight: 31
            symbol: "end"; text: "Hang up"; fill: "#943344"; objectName: "hangup-mail-compact"
            onClicked: view.session.hangUpVoicemail()
        }
    }
    Rectangle {
        visible: !view.compact; Layout.fillWidth: true; implicitHeight: 47; radius: 11; color: "#2d293e"
        RowLayout {
            anchors.fill: parent; anchors.margins: 11; spacing: 10
            CallMotion { kind: "incoming-voice"; accent: "#c5a6fa"; animate: view.visible && !view.compact; Layout.preferredWidth: 25 }
            Text { textFormat: Text.PlainText; maximumLineCount: 2; elide: Text.ElideRight; text: view.party?.name ? "You’ve reached " + view.party.name + "’s voicemail." : "You’ve reached the mailbox for " + (view.party?.number || "") + "."; Layout.fillWidth: true; wrapMode: Text.Wrap; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 13 }
        }
    }
    CallButton {
        visible: !view.compact; Layout.fillWidth: true; implicitHeight: 38
        symbol: "end"; text: "Hang up"; fill: "#aa354a"; objectName: "hangup-mail"
        onClicked: view.session.hangUpVoicemail()
    }
}
