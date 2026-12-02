import QtQuick
import QtQuick.Layouts
import QtQuick.Controls
import QtQuick.Controls.impl as ControlsImpl
import Quickshell
import qs.StatusbarApp.BarTheme

FocusScope {
    id: page
    required property var handle
    required property string heading
    property bool nested: false
    signal back()
    signal finished()
    readonly property var symbolicFolders: ({
        "bluetooth-disabled-symbolic": "status",
        "bluetooth-disconnected-symbolic": "status",
        "bluetooth-symbolic": "devices",
        "application-x-addon-symbolic": "mimetypes"
    })
    QsMenuOpener { id: opener; menu: page.handle }
    function choose(entry): void {
        if (!entry || !entry.enabled || entry.isSeparator) return
        if (entry.hasChildren) {
            child.setSource(Qt.resolvedUrl("TrayMenuLevel.qml"), {handle: entry, heading: entry.text.replace(/_/g,""), nested:true})
        } else {
            entry.triggered()
            page.finished()
        }
    }
    ColumnLayout {
        anchors.fill: parent; visible: !child.item; spacing: 7
        RowLayout {
            Layout.fillWidth: true
            ToolButton { visible: page.nested; text: "‹"; onClicked: page.back() }
            Text { Layout.fillWidth: true; text: page.heading; color: Theme.on_background; font.family: Theme.fontFamily; font.pixelSize: 18; font.weight: Font.DemiBold; elide: Text.ElideRight }
            PanelButton { glyph: "󰅖"; label: "Close menu"; size: 28; onClicked: page.finished() }
        }
        ListView {
            id: list; Layout.fillWidth: true; Layout.fillHeight: true; clip: true; spacing: 2
            model: opener.children
            keyNavigationEnabled: true
            Keys.onReturnPressed: page.choose(currentItem?.entry)
            Keys.onRightPressed: if (currentItem?.entry?.hasChildren) page.choose(currentItem.entry)
            Keys.onLeftPressed: if (page.nested) page.back()
            ScrollBar.vertical: ScrollBar {}
            delegate: Rectangle {
                id: row
                required property var modelData
                required property int index
                readonly property var entry: modelData
                readonly property string iconName: String(entry.icon || "").split("/").pop().split("?")[0]
                readonly property string symbolicFolder: page.symbolicFolders[iconName] ?? ""
                width: list.width; height: entry.isSeparator ? 6 : 29
                radius: 8
                color: !entry.isSeparator && (hit.containsMouse || (list.activeFocus && ListView.isCurrentItem)) ? Theme.hover : "transparent"
                Rectangle { visible: row.entry.isSeparator; anchors.centerIn: parent; width: parent.width - 12; height: 1; color: Theme.edge }
                RowLayout {
                    anchors.fill: parent; anchors.leftMargin: 7; anchors.rightMargin: 7
                    visible: !row.entry.isSeparator; opacity: row.entry.enabled ? 1 : .45
                    ControlsImpl.IconImage {
                        visible: !!row.entry.icon && status !== Image.Error
                        Layout.preferredWidth: 17; Layout.preferredHeight: 17
                        source: row.symbolicFolder
                            ? "file:///usr/share/icons/Adwaita/symbolic/" + row.symbolicFolder + "/" + row.iconName + ".svg"
                            : row.entry.icon
                        color: row.symbolicFolder ? Theme.muted : "transparent"
                        fillMode: Image.PreserveAspectFit
                    }
                    Text { visible: row.entry.checkState === Qt.Checked; text: "✓"; color: Theme.primary }
                    Text { Layout.fillWidth: true; text: row.entry.text.replace(/_/g,""); font.family: Theme.fontFamily; font.pixelSize: 13; color: Theme.on_background; elide: Text.ElideRight }
                    Text { visible: row.entry.hasChildren; text: "›"; color: Theme.muted }
                }
                MouseArea { id: hit; anchors.fill: parent; hoverEnabled: true; enabled: row.entry.enabled && !row.entry.isSeparator; cursorShape: Qt.PointingHandCursor; onClicked: page.choose(row.entry) }
            }
        }
    }
    Loader {
        id: child; anchors.fill: parent
        onLoaded: item.forceActiveFocus()
    }
    Connections {
        target: child.item
        function onBack(): void { child.source = ""; list.forceActiveFocus() }
        function onFinished(): void { page.finished() }
    }
    onActiveFocusChanged: if (activeFocus && !child.item && !list.activeFocus) list.forceActiveFocus()
}
