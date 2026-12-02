import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: view
    required property PhoneBook book
    required property bool available
    property bool mailOnly: false
    property string filter: "All"
    property alias search: query.text
    readonly property string prefix: mailOnly ? "mail" : "recent"
    readonly property var rows: book.history.filter(r => {
        if (mailOnly && !r.mailbox) return false
        if (!mailOnly && ((filter === "Missed" && !["Missed","Sent to voicemail"].includes(r.status))
                || (filter === "Calls" && r.mode !== "voice") || (filter === "Video" && r.mode !== "video"))) return false
        return book.matches(book.target(r.number,r.name),query.text)
    })
    signal dial(string mode, string number, string name)
    signal quick(string number, string name)
    spacing: 9
    RowLayout {
        Layout.fillWidth: true
        PhoneText { Layout.fillWidth: true; text: view.mailOnly ? "Voicemail" : "Recents"; font.pixelSize: 21; font.weight: Font.DemiBold }
        PhoneField {
            id: query; Layout.preferredWidth: Math.min(196, view.width*.49); implicitHeight: 31
            symbol: "search"; placeholderText: view.mailOnly ? "Search voicemail" : "Search calls"; objectName: view.prefix + "-search"
        }
    }
    RowLayout {
        visible: !view.mailOnly; spacing: 5
        Repeater {
            model: ["All","Missed","Calls","Video"]
            delegate: CallButton {
                required property string modelData
                text: modelData; implicitWidth: Math.max(46, implicitContentWidth + 18); implicitHeight: 27
                accessibleLabel: modelData === "Calls" ? "Voice calls" : modelData; objectName: "filter-" + modelData; active: view.filter === modelData
                fill: active ? "#55416d" : "#302f43"; iconInk: Theme.primary
                onClicked: view.filter = modelData
            }
        }
    }
    Item {
        Layout.fillWidth: true; Layout.fillHeight: true
        ListView {
            id: list; anchors.fill: parent; clip: true; model: view.rows; spacing: 1
            boundsBehavior: Flickable.StopAtBounds; ScrollBar.vertical: ScrollBar {}
            delegate: Item {
                id: row
                required property var modelData
                required property int index
                readonly property var party: view.book.target(modelData.number, modelData.name)
                readonly property string status: modelData.status === "Completed" ? (modelData.direction === "incoming" ? "Incoming" : "Outgoing") : modelData.status
                readonly property bool missed: ["Missed","Declined"].includes(modelData.status)
                width: list.width; height: 58
                Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: "#3d394d" }
                RowLayout {
                    anchors.fill: parent; anchors.rightMargin: 5; spacing: 6
                    AbstractButton {
                        id: detail; Layout.fillWidth: true; Layout.fillHeight: true; Layout.minimumWidth: 0; padding: 0; hoverEnabled: true
                        Accessible.name: "Quick actions for " + (row.party.name || row.party.number)
                        objectName: view.prefix + "-details-" + row.index
                        onClicked: view.quick(row.party.number,row.party.name)
                        background: Rectangle { radius: 8; color: detail.hovered || detail.visualFocus ? Theme.hover : "transparent" }
                        contentItem: Item {
                            RowLayout {
                                anchors.fill: parent; anchors.leftMargin: 3; spacing: 8
                                ContactBadge { person: view.book.person(row.party.number) || row.party; Layout.preferredWidth: 31; Layout.preferredHeight: 31 }
                                ColumnLayout {
                                    Layout.fillWidth: true; spacing: 1
                                    PhoneText { Layout.fillWidth: true; text: row.party.name || row.party.number; font.weight: Font.DemiBold; font.pixelSize: 14 }
                                    RowLayout {
                                        Layout.fillWidth: true; spacing: 5
                                        CallIcon { Layout.preferredWidth: 12; Layout.preferredHeight: 12; symbol: view.mailOnly ? "voicemail" : row.modelData.mode === "video" ? "video" : row.modelData.direction === "incoming" ? "received" : "sent"; ink: row.missed ? "#ff9ba7" : row.modelData.mode === "video" || view.mailOnly ? Theme.primary : Theme.mint }
                                        PhoneText { Layout.fillWidth: true; font.pixelSize: 11; color: row.missed ? "#ffabb0" : Theme.muted; text: row.status + (row.modelData.greetingName ? " · " + row.modelData.greetingName : "") + (row.modelData.duration ? " · " + view.book.duration(row.modelData.duration) : "") }
                                    }
                                }
                                PhoneText { visible: list.width > 388; text: view.book.stamp(row.modelData.at); font.pixelSize: 11; color: Theme.muted }
                            }
                        }
                        HoverHandler { cursorShape: Qt.PointingHandCursor }
                    }
                    Repeater {
                        model: ["voice","video"]
                        delegate: CallButton {
                            required property string modelData
                            implicitWidth: 29; implicitHeight: 29; symbol: modelData === "voice" ? "phone" : "video"
                            iconSize: 15; iconInk: modelData === "voice" ? Theme.mint : Theme.primary
                            enabled: view.available; accessibleLabel: (modelData === "voice" ? "Call " : "Video call ") + (row.party.name || row.party.number)
                            objectName: view.prefix + "-" + modelData + "-" + row.index
                            onClicked: view.dial(modelData,row.party.number,row.party.name)
                        }
                    }
                }
            }
        }
        Column {
            anchors.centerIn: parent; spacing: 8; visible: !view.rows.length
            Rectangle {
                anchors.horizontalCenter: parent.horizontalCenter; width: 43; height: 43; radius: 14; color: "#383246"
                CallIcon { anchors.centerIn: parent; width: 23; height: width; symbol: view.mailOnly ? "voicemail" : "history"; ink: Theme.primary }
            }
            PhoneText { anchors.horizontalCenter: parent.horizontalCenter; text: query.text || view.filter !== "All" ? "No matching calls" : view.mailOnly ? "No voicemail yet" : "No recent calls"; color: Theme.muted; font.pixelSize: 14 }
        }
    }
}
