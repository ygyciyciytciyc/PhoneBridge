import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    id: center
    required property LivePhoneBridge live
    signal pairRequested()
    signal backupsRequested()
    signal remoteRequested()
    spacing: 8
    RowLayout {
        Layout.fillWidth: true
        PhoneText { Layout.fillWidth: true; text: "Devices"; font.pixelSize: 22; font.weight: Font.DemiBold }
        CallButton { text: "Backups"; symbol: "folder"; onClicked: center.backupsRequested() }
        CallButton { text: "Remote control"; symbol: "device"; onClicked: center.remoteRequested() }
        CallButton { text: "Pair phone"; symbol: "plus"; onClicked: center.pairRequested() }
    }
    PhoneText {
        visible: !center.live.devices.length
        text: "Pair a phone to see its battery, connection and call settings."
        Layout.fillWidth: true; wrapMode: Text.WordWrap
    }
    ListView {
        id: devices
        Layout.fillWidth: true; Layout.fillHeight: true; clip: true; spacing: 8
        model: center.live.devices
        delegate: Rectangle {
            id: card
            required property var modelData
            readonly property var device: modelData
            width: ListView.view.width; implicitHeight: contents.implicitHeight + 20
            color: "#2d2b3d"; radius: 10
            border.color: device.selected ? "#8b719f" : "#4a4358"
            ColumnLayout {
                id: contents
                anchors.left: parent.left; anchors.right: parent.right; anchors.top: parent.top
                anchors.margins: 10; spacing: 3
                RowLayout {
                    Layout.fillWidth: true
                    PhoneText { Layout.fillWidth: true; text: card.device.label || card.device.model; font.weight: Font.DemiBold; font.pixelSize: 15 }
                    PhoneText { text: card.device.selected ? "Selected" : card.device.connected ? "Connected" : card.device.paused ? "Paused" : "Offline" }
                }
                PhoneText {
                    Layout.fillWidth: true; wrapMode: Text.WordWrap
                    text: card.device.connected ? ["Wi-Fi Direct",
                        card.device.wifiFrequencyMHz ? card.device.wifiFrequencyMHz + " MHz" : "",
                        Number.isInteger(card.device.battery) ? card.device.battery + "%" + (card.device.charging ? " · Charging" : "") : "Battery unavailable",
                        card.device.callCount ? card.device.callCount + (card.device.callCount===1 ? " call" : " calls") : ""].filter(Boolean).join("   ·   ")
                        : card.device.lastSeen ? "Last seen " + new Date(card.device.lastSeen).toLocaleString(Qt.locale(), Locale.ShortFormat) : "Waiting for connection"
                }
                Flow {
                    Layout.fillWidth: true; spacing: 5
                    CheckBox { id: notificationsBox; contentItem: PhoneText { text: notificationsBox.text; leftPadding: notificationsBox.indicator.width + notificationsBox.spacing }
                        objectName: "notifications-"+card.device.id; text: "Notifications"; checked: card.device.policy.notifications
                        onClicked: center.live.manage("device.policy",card.device.id,{notifications:checked}) }
                    CheckBox { id: audioBox; contentItem: PhoneText { text: audioBox.text; leftPadding: audioBox.indicator.width + audioBox.spacing }
                        objectName: "audio-"+card.device.id; text: "PC call audio"; checked: card.device.policy.audio
                        onClicked: center.live.manage("device.policy",card.device.id,{audio:checked}) }
                }
                Flow {
                    Layout.fillWidth: true; spacing: 5
                    CallButton { visible: card.device.connected && !card.device.selected; objectName: "focus-"+card.device.id; text: "Select"; onClicked: center.live.manage("device.select",card.device.id) }
                    CallButton { text: card.device.connected ? "Disconnect" : "Reconnect"
                        onClicked: center.live.manage(card.device.connected ? "device.disconnect" : "device.connect",card.device.id) }
                    CallButton { text: "Forget"; onClicked: { forget.deviceId=card.device.id; forget.deviceName=card.device.label; forget.open() } }
                }
            }
        }
        ScrollBar.vertical: ScrollBar {}
    }
    Dialog {
        id: forget
        property string deviceId
        property string deviceName
        implicitWidth: 280; title: "Forget " + deviceName + "?"
        modal: true; anchors.centerIn: parent; standardButtons: Dialog.Cancel | Dialog.Ok
        Label { text: "Pair this phone again to reconnect." }
        onAccepted: center.live.manage("device.forget",deviceId)
    }
}
