import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: menu
    required property CallSession session
    readonly property VoicemailStore library: session.voicemailStore
    readonly property var effective: library.forNumber(session.temporaryParty.number)
    property bool expanded: false
    property string selectedId: ""
    property bool remember: false
    readonly property var selected: library.lookup(selectedId) || effective
    spacing: 6
    function reset() { expanded = false; selectedId = ""; remember = false }
    onVisibleChanged: if (!visible) reset()
    RowLayout {
        Layout.fillWidth: true; spacing: 4
        AbstractButton {
            id: direct
            Layout.fillWidth: true; implicitHeight: 47; padding: 0; hoverEnabled: true
            objectName: "send-to-voicemail"; Accessible.name: "Send to voicemail using " + menu.effective.name
            onClicked: menu.session.sendToVoicemail()
            background: Rectangle {
                radius: 9; color: direct.hovered || direct.down ? "#4a395e" : "#383046"
                border.width: direct.visualFocus ? 1 : 0; border.color: Theme.primary
            }
            contentItem: Item {
                RowLayout {
                    anchors.fill: parent; anchors.leftMargin: 12; anchors.rightMargin: 9; spacing: 9
                    CallIcon { Layout.preferredWidth: 18; Layout.preferredHeight: 18; symbol: "voicemail"; ink: Theme.primary }
                    ColumnLayout {
                        Layout.fillWidth: true; spacing: 1
                        PhoneText { Layout.fillWidth: true; text: "Send to voicemail"; font.weight: Font.DemiBold }
                        PhoneText { Layout.fillWidth: true; text: menu.effective.name + " · Default"; font.pixelSize: 11; color: Theme.muted }
                    }
                }
            }
            HoverHandler { cursorShape: Qt.PointingHandCursor }
        }
        CallButton {
            implicitWidth: 40; implicitHeight: 47; fill: "#383046"; iconInk: Theme.primary
            symbol: menu.expanded ? "up" : "down"; accessibleLabel: "Choose a voicemail greeting"
            objectName: "greeting-picker-toggle"; active: menu.expanded
            onClicked: {
                const open = !menu.expanded
                menu.reset(); menu.expanded = open
                menu.session.touchOptions()
            }
        }
    }
    Rectangle {
        visible: menu.expanded; Layout.fillWidth: true; implicitHeight: options.implicitHeight + 16
        color: "#222132"; radius: 10; border.color: "#453e54"
        ColumnLayout {
            id: options
            anchors.left: parent.left; anchors.right: parent.right; anchors.top: parent.top; anchors.margins: 8; spacing: 4
            PhoneText { text: "Select greeting"; Layout.leftMargin: 5; color: Theme.muted; font.pixelSize: 12 }
            ListView {
                id: choices
                Layout.fillWidth: true; Layout.preferredHeight: Math.min(contentHeight, 166)
                model: menu.library.greetings; clip: true; spacing: 1; boundsBehavior: Flickable.StopAtBounds
                onMovementStarted: menu.session.touchOptions()
                ScrollBar.vertical: ScrollBar {}
                delegate: GreetingOption {
                    required property var modelData
                    width: choices.width; label: modelData.name; selected: menu.selected.id === modelData.id
                    note: modelData.id === menu.effective.id ? "Default" : ""
                    objectName: "incoming-greeting-" + modelData.id
                    onClicked: { menu.selectedId = modelData.id; menu.session.touchOptions() }
                }
            }
            Rectangle { Layout.fillWidth: true; height: 1; color: "#443e51" }
            AbstractButton {
                id: keep
                Layout.fillWidth: true; implicitHeight: 30; padding: 0; hoverEnabled: true
                objectName: "remember-greeting"; enabled: menu.library.book.dialable(menu.session.temporaryParty.number)
                Accessible.name: "Remember for this number"; Accessible.role: Accessible.CheckBox; Accessible.checked: menu.remember
                onClicked: { menu.remember = !menu.remember; menu.session.touchOptions() }
                opacity: enabled ? 1 : .45
                background: Rectangle { radius: 7; color: keep.hovered ? Theme.hover : "transparent"; border.width: keep.visualFocus ? 1 : 0; border.color: Theme.primary }
                contentItem: Item {
                    RowLayout {
                        anchors.fill: parent; anchors.leftMargin: 9; spacing: 9
                        Rectangle {
                            implicitWidth: 16; implicitHeight: 16; radius: 5; border.color: menu.remember ? Theme.primary : "#918ca5"
                            color: menu.remember ? "#534165" : "transparent"
                            CallIcon { anchors.centerIn: parent; visible: menu.remember; width: 12; height: 12; symbol: "check"; ink: Theme.primary }
                        }
                        PhoneText { Layout.fillWidth: true; text: "Remember for this number" }
                    }
                }
                HoverHandler { cursorShape: keep.enabled ? Qt.PointingHandCursor : Qt.ArrowCursor }
            }
            CallButton {
                id: confirm
                Layout.fillWidth: true; fill: "#624983"
                FontMetrics { id: metrics; font.family: Theme.fontFamily; font.pixelSize: 13; font.weight: Font.Medium }
                accessibleLabel: "Send to " + menu.selected.name
                text: metrics.elidedText(accessibleLabel, Qt.ElideRight, Math.max(50, options.width - 22))
                objectName: "send-selected-greeting"; onClicked: menu.session.sendToVoicemail(menu.selected.id, menu.remember)
            }
        }
    }
}
