import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import qs.AttachedPanels
import qs.StatusbarApp.BarTheme

AttachedPanel {
    id: launcher
    panelKey: "dock-launcher"
    fromBottom: true
    property int dockWidth: 470
    bodyWidth: Math.min(486,Math.max(330,dockWidth-52))
    bodyHeight: 356
    readonly property var matches: {
        const words = search.text.trim().toLowerCase().split(/\s+/).filter(Boolean)
        return DesktopEntries.applications.values.filter(entry => {
            const text = [entry.name,entry.genericName,entry.id,(entry.keywords || []).join(" ")].join(" ").toLowerCase()
            return words.every(word => text.includes(word))
        }).sort((a,b) => a.name.localeCompare(b.name))
    }
    onMatchesChanged: if (apps) apps.currentIndex = matches.length ? 0 : -1
    function launch(entry): void {
        if (!entry) return
        close()
        entry.execute()
    }
    onIsOpenChanged: if (isOpen) { search.text = ""; apps.currentIndex = 0; Qt.callLater(search.forceActiveFocus) }
    IpcHandler {
        target: "dock-launcher"
        function toggle(output: string, height: int, width: int): void {
            launcher.dockScreen = Quickshell.screens.find(s => s.name === output) ?? PanelState.bar?.screen
            launcher.dockWidth = width; launcher.dockHeight = height; launcher.toggle()
        }
        function close(): void { launcher.close() }
    }
    ColumnLayout {
        anchors.fill: parent; spacing: 9
        TextField {
            id: search
            Layout.fillWidth: true; Layout.preferredHeight: 38
            placeholderText: "Search applications"; placeholderTextColor: Theme.muted
            color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 15
            background: Rectangle { radius: 11; color: Theme.surface_container_high; border.color: "#625972" }
            leftPadding: 12
            onAccepted: launcher.launch(launcher.matches[apps.currentIndex])
            Keys.onDownPressed: if (apps.currentIndex < apps.count-1) apps.incrementCurrentIndex()
            Keys.onUpPressed: if (apps.currentIndex > 0) apps.decrementCurrentIndex()
        }
        ListView {
            id: apps; Layout.fillWidth: true; Layout.fillHeight: true; clip: true; spacing: 2
            model: launcher.matches; highlightMoveDuration: 0
            ScrollBar.vertical: ScrollBar {}
            delegate: Rectangle {
                id: row; required property var modelData; required property int index
                width: apps.width; height: 34; radius: 8
                color: (index === apps.currentIndex || pointer.containsMouse) ? "#423d55" : "transparent"
                RowLayout {
                    anchors.fill: parent; anchors.leftMargin: 8; anchors.rightMargin: 9; spacing: 9
                    Image { Layout.preferredWidth: 24; Layout.preferredHeight: 24; source: Quickshell.iconPath(row.modelData.icon, "application-x-executable"); fillMode: Image.PreserveAspectFit }
                    Text { Layout.fillWidth: true; text: row.modelData.name; elide: Text.ElideRight; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 13 }
                }
                MouseArea { id: pointer; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: launcher.launch(row.modelData) }
            }
            Text { anchors.centerIn: parent; visible: apps.count === 0; text: "No applications found"; font.family: Theme.fontFamily; color: Theme.muted }
        }
    }
}
