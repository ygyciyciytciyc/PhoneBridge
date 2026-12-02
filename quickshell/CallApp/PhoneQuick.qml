import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

Item {
    id: view
    required property PhoneBook book
    required property var party
    required property bool available
    readonly property var recent: book.history.filter(r => book.key(r.number) === book.key(party.number)).slice(0,2)
    readonly property var reminder: book.reminders.find(r => book.key(r.number) === book.key(party.number))
    property bool scheduling: false
    onPartyChanged: { quickPad.number = ""; scheduling = false }
    signal dial(string mode, string number)
    signal ring(string number)
    signal historyRequested(string number)
    function schedule(minutes) {
        const date = new Date()
        if (minutes > 0) date.setMinutes(date.getMinutes()+minutes)
        else { date.setDate(date.getDate()+1); date.setHours(9,0,0,0) }
        book.schedule(party,date.getTime()); scheduling = false
    }
    readonly property int gutter: width < 440 ? 9 : 15
    ColumnLayout {
        anchors.left: parent.left; anchors.right: divider.left; anchors.rightMargin: view.gutter
        anchors.top: parent.top; anchors.bottom: parent.bottom; spacing: 7
        RowLayout {
            Layout.fillWidth: true; spacing: 9
            ContactBadge { person: view.book.person(view.party.number) || view.party; Layout.preferredWidth: 42; Layout.preferredHeight: 42 }
            ColumnLayout {
                Layout.fillWidth: true; spacing: 2
                PhoneText { Layout.fillWidth: true; text: view.party.name || view.party.number; font.pixelSize: 17; font.weight: Font.DemiBold }
                PhoneText { Layout.fillWidth: true; text: view.party.name ? view.party.number : "Unsaved number"; color: Theme.muted; font.pixelSize: 12 }
            }
        }
        PhoneDialActions { Layout.fillWidth: true; enabled: view.available; prefix: "quick-contact"; compact: true; onDial: mode => view.dial(mode,view.party.number) }
        RowLayout {
            Layout.fillWidth: true; spacing: 6
            CallButton { Layout.fillWidth: true; implicitHeight: 31; text: "Schedule"; symbol: "calendar"; iconSize: 14; active: view.scheduling; objectName: "schedule"; onClicked: view.scheduling = !view.scheduling }
            CallButton { Layout.fillWidth: true; implicitHeight: 31; text: "Ring preview"; symbol: "bell"; iconSize: 14; enabled: view.available; objectName: "ring"; onClicked: view.ring(view.party.number) }
        }
        Flow {
            visible: view.scheduling; Layout.fillWidth: true; spacing: 4
            Repeater {
                model: [{label:"15 min", minutes:15},{label:"1 hour",minutes:60},{label:"Tomorrow 09:00",minutes:0}]
                delegate: CallButton {
                    required property var modelData
                    implicitHeight: 26; text: modelData.label; objectName: "schedule-" + modelData.minutes
                    onClicked: view.schedule(modelData.minutes)
                }
            }
        }
        RowLayout {
            visible: !!view.reminder; Layout.fillWidth: true; spacing: 5
            CallIcon { symbol: "calendar"; ink: Theme.primary; Layout.preferredWidth: 14; Layout.preferredHeight: 14 }
            PhoneText { text: view.reminder ? view.book.stamp(view.reminder.at) : ""; Layout.fillWidth: true; font.pixelSize: 12; color: Theme.primary }
            CallButton { implicitWidth: 24; implicitHeight: 23; symbol: "close"; accessibleLabel: "Cancel reminder"; objectName: "cancel-schedule"; onClicked: view.book.removeReminder(view.reminder.id) }
        }
        Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: "#474355" }
        RowLayout {
            Layout.fillWidth: true
            PhoneText { Layout.fillWidth: true; text: "Recent calls"; font.weight: Font.DemiBold }
            CallButton { text: "View all"; implicitHeight: 25; fill: "transparent"; ink: Theme.primary; objectName: "quick-history"; onClicked: view.historyRequested(view.party.number) }
        }
        Repeater {
            model: view.recent
            delegate: RowLayout {
                required property var modelData
                Layout.fillWidth: true; spacing: 6
                CallIcon { symbol: modelData.mode === "video" ? "video" : modelData.direction === "incoming" ? "received" : "sent"; ink: modelData.mode === "video" ? Theme.primary : Theme.mint; Layout.preferredWidth: 14; Layout.preferredHeight: 14 }
                PhoneText { Layout.fillWidth: true; text: modelData.status + (modelData.duration ? " · " + view.book.duration(modelData.duration) : ""); font.pixelSize: 12 }
                PhoneText { visible: view.width > 480; text: view.book.stamp(modelData.at); font.pixelSize: 11; color: Theme.muted }
            }
        }
        PhoneText { visible: !view.recent.length; text: "No calls with this contact yet."; color: Theme.muted; font.pixelSize: 12 }
        Item { Layout.fillHeight: true }
    }
    Rectangle { id: divider; x: quickPad.x - view.gutter; width: 1; height: parent.height; color: "#474355" }
    PhoneDialPad {
        id: quickPad; width: Math.round(view.width*.39)
        anchors.right: parent.right; anchors.top: parent.top; anchors.bottom: parent.bottom
        book: view.book; prefix: "quick-pad"; compact: true; fallbackNumber: view.party.number; available: view.available
        onDial: (mode, number) => view.dial(mode,number)
    }
}
