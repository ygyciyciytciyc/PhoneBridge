import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

Item {
    id: view
    required property PhoneBook book
    required property string selectedNumber
    required property bool available
    property alias search: query.text
    readonly property var results: book.contacts.filter(p => book.matches(p, query.text))
    property string numberlessId: ""
    readonly property var person: results.find(p => numberlessId ? p.contactId === numberlessId && !p.number : !!selectedNumber && book.key(p.number) === book.key(selectedNumber)) || results[0] || null
    signal selected(string number)
    signal quick(string number)
    signal dial(string mode, string number)
    readonly property int gutter: width < 440 ? 9 : 15
    ColumnLayout {
        id: contactList; width: Math.round(view.width*.43)
        anchors.left: parent.left; anchors.top: parent.top; anchors.bottom: parent.bottom; spacing: 8
        PhoneText { text: "Contacts"; font.pixelSize: 21; font.weight: Font.DemiBold }
        PhoneField { id: query; Layout.fillWidth: true; symbol: "search"; placeholderText: "Search contacts"; objectName: "contact-search" }
        ListView {
            Layout.fillWidth: true; Layout.fillHeight: true; clip: true; spacing: 3
            model: view.results; boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}
            delegate: AbstractButton {
                id: row
                required property var modelData
                readonly property bool chosen: view.person === modelData
                width: ListView.view.width; height: 36; padding: 0; hoverEnabled: true
                Accessible.name: modelData.name + (modelData.favorite ? ", favorite" : "")
                objectName: "contact-" + view.book.key(modelData.number)
                onClicked: {view.numberlessId = modelData.number ? "" : modelData.contactId; view.selected(modelData.number)}
                background: Rectangle { radius: 9; color: row.chosen ? "#4c3b64" : row.hovered ? Theme.hover : "transparent"; border.width: row.visualFocus || row.chosen ? 1 : 0; border.color: row.visualFocus ? Theme.primary : "#6b527f" }
                contentItem: Item {
                    RowLayout {
                        anchors.fill: parent; anchors.leftMargin: 7; anchors.rightMargin: 8; spacing: 8
                        ContactBadge { person: row.modelData; Layout.preferredWidth: 26; Layout.preferredHeight: 26 }
                        PhoneText { text: row.modelData.name; Layout.fillWidth: true; font.weight: row.chosen ? Font.DemiBold : Font.Normal }
                        CallIcon { visible: row.modelData.favorite; symbol: "star"; filled: true; ink: "#e5bf74"; Layout.preferredWidth: 13; Layout.preferredHeight: 13 }
                    }
                }
                HoverHandler { cursorShape: Qt.PointingHandCursor }
            }
        }
        PhoneText { Layout.fillWidth: true; text: view.results.length + (view.results.length === 1 ? " contact" : " contacts"); color: Theme.muted; font.pixelSize: 11 }
    }
    Rectangle { id: divider; x: contactList.width + view.gutter; width: 1; height: parent.height; color: "#474355" }
    Item {
        anchors.left: divider.right; anchors.leftMargin: view.gutter
        anchors.right: parent.right; anchors.top: parent.top; anchors.bottom: parent.bottom
        ColumnLayout {
            anchors.fill: parent; visible: !!view.person; spacing: 8
            RowLayout {
                Layout.fillWidth: true
                Item { Layout.fillWidth: true }
                CallButton {
                    implicitWidth: 29; implicitHeight: 27; symbol: "star"; iconInk: view.person?.favorite ? "#f0c873" : Theme.muted
                    enabled: !!view.person?.number; active: !!view.person?.favorite; objectName: "favorite"; accessibleLabel: active ? "Remove favorite" : "Add favorite"
                    onClicked: view.book.favorite(view.person.number)
                }
            }
            Item { Layout.fillHeight: true; Layout.preferredHeight: 1 }
            ContactBadge { person: view.person; Layout.alignment: Qt.AlignHCenter; Layout.preferredWidth: 61; Layout.preferredHeight: 61 }
            PhoneText { Layout.fillWidth: true; horizontalAlignment: Text.AlignHCenter; text: view.person?.name || ""; font.pixelSize: 22; font.weight: Font.DemiBold }
            PhoneText { Layout.fillWidth: true; horizontalAlignment: Text.AlignHCenter; text: view.person?.number || "No phone number"; color: Theme.muted; font.features: {"tnum":1} }
            Item { Layout.fillHeight: true; Layout.preferredHeight: 1 }
            PhoneDialActions { Layout.fillWidth: true; enabled: view.available && !!view.person?.number; prefix: "contact"; compact: view.width < 440; onDial: mode => view.dial(mode,view.person.number) }
            CallButton { Layout.fillWidth: true; enabled: !!view.person?.number; symbol: "more"; text: "Quick actions"; implicitHeight: 33; objectName: "open-quick"; onClicked: view.quick(view.person.number) }
        }
        PhoneText { anchors.centerIn: parent; visible: !view.person; text: "No matching contacts"; color: Theme.muted }
    }
}
