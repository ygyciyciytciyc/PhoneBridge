import Quickshell
import Quickshell.Wayland
import Quickshell.Hyprland
import Quickshell.Io
import Quickshell.Services.Mpris
import QtQuick
import QtQuick.Layouts
import QtQuick.Controls
import QtQuick.Effects
import qs.StatusbarApp.BarTheme

import Quickshell.Widgets
import qs.AttachedPanels

AttachedPanel {
    id: root

    property var player: null

    panelKey: "ytmusic"
    bodyWidth: 612
    bodyHeight: 403

    property var speedDial: []
    property var playlists: []
    property var searchResults: []
    property string searchQuery: ""
    property string speedDialSource: "Speed Dial"
    property string lastError: ""
    property string helperStatus: ""
    property int currentTab: 0

    readonly property string homeDir: Quickshell.env("HOME")
    readonly property string xdgConfigHome:
        Quickshell.env("XDG_CONFIG_HOME")
            || (homeDir + "/.config")
    readonly property string xdgDataHome:
        Quickshell.env("XDG_DATA_HOME")
            || (homeDir + "/.local/share")
    readonly property string xdgCacheHome:
        Quickshell.env("XDG_CACHE_HOME")
            || (homeDir + "/.cache")

    property string authPath:
        xdgConfigHome + "/ytmusic-quickshell/browser.json"
    property string helperPath:
        xdgDataHome + "/quickshell-ytmusic/ytmusic_data.py"
    property string pythonBinary:
        xdgDataHome + "/quickshell-ytmusic/venv/bin/python"
    property string cachePath:
        xdgCacheHome + "/ytmusic-quickshell/widget.json"

    readonly property bool repeatOne:
        player !== null
        && player.loopSupported
        && player.loopState === MprisLoopState.Track

    readonly property var speedTiles: speedDial.slice(0, 9)

    function pearControl(action): void {
        Quickshell.execDetached([
            pythonBinary,
            helperPath,
            "pear-control",
            action
        ])
    }

    function previous(): void {
        pearControl("previous")
    }

    function togglePlaying(): void {
        pearControl("toggle-play")
    }

    function next(): void {
        // The helper clears Pear repeat-one before manually advancing.
        pearControl("next")
    }

    function toggleRepeat(): void {
        pearControl("toggle-repeat-one")
    }

    function setVolume(value): void {
        if (!player || !player.canControl || !player.volumeSupported)
            return

        player.volume = Math.max(0, Math.min(1, value))
    }

    function parseCache(): void {
        if (!dataFile.loaded)
            return

        const raw = dataFile.text()
        if (!raw || raw.trim().length === 0)
            return

        try {
            const data = JSON.parse(raw)
            speedDial = data.speed_dial || []
            playlists = data.playlists || []
            speedDialSource = data.speed_dial_source || "Speed Dial"
            lastError = ""
        } catch (e) {
            lastError = "Could not parse YT Music cache: " + e
        }
    }

    function refreshData(force): void {
        if (refreshProcess.running)
            return

        helperStatus = force ? "Refreshing…" : "Syncing…"
        lastError = ""

        refreshProcess.exec([
            pythonBinary,
            helperPath,
            "refresh",
            "--auth", authPath,
            "--out", cachePath,
            "--max-age", force ? "0" : "1200"
        ])
    }

    function runSearch(): void {
        const query = searchQuery.trim()

        if (query.length === 0) {
            searchResults = []
            return
        }

        if (searchProcess.running)
            return

        helperStatus = "Searching…"
        lastError = ""

        searchProcess.exec([
            pythonBinary,
            helperPath,
            "search",
            "--auth", authPath,
            "--query", query,
            "--limit", "18"
        ])
    }

    function resolveEntry(entry): void {
        if (!entry || !player)
            return

        if (entry.random) {
            const candidates = speedDial.filter(
                x => x && x.playable !== false
            )
            if (candidates.length === 0)
                return

            const pick = candidates[
                Math.floor(Math.random() * candidates.length)
            ]
            resolveEntry(pick)
            return
        }

        if (!entry.target_kind || !entry.target_id) {
            lastError = "That item has no playable target."
            return
        }

        if (resolveProcess.running)
            return

        lastError = ""

        if (entry.target_kind === "playlist") {
            helperStatus = "Opening shuffled playlist in Pear…"

            resolveProcess.exec([
                pythonBinary,
                helperPath,
                "pear-open-playlist",
                "--id", entry.target_id,
                "--player", "YoutubeMusic",
                "--delay", "0.85"
            ])
            return
        }

        helperStatus = "Loading " + (entry.title || "music") + " into Pear…"

        resolveProcess.exec([
            pythonBinary,
            helperPath,
            "pear-play",
            "--auth", authPath,
            "--kind", entry.target_kind,
            "--id", entry.target_id,
            "--limit", "100"
        ])
    }

    onIsOpenChanged: {
        if (isOpen) {
            dataFile.reload()
            refreshData(false)
        }
    }

    IpcHandler {
        target: "ytmusic"
        function toggle(): void { root.toggle() }
        function open(): void { root.open() }
        function close(): void { root.close() }
        function refresh(): void { root.refreshData(true) }
    }

    readonly property bool timed: !!player && player.lengthSupported && player.positionSupported && player.length > 0
    function stamp(seconds): string {
        const value = Math.max(0, Math.floor(seconds || 0))
        return Math.floor(value/60) + ":" + String(value%60).padStart(2, "0")
    }
    function skipBy(seconds): void {
        if (timed && player.canSeek) player.position = Math.max(0, Math.min(player.length, player.position + seconds))
    }
    Timer {
        repeat: true; interval: 1000
        running: root.isOpen && root.timed && root.player.isPlaying
        onTriggered: root.player.positionChanged()
    }
    ColumnLayout {
        anchors.fill: parent
        spacing: 7
        RowLayout {
            Layout.fillWidth: true
            spacing: 13
            ClippingRectangle {
                Layout.preferredWidth: 55; Layout.preferredHeight: 55
                radius: 10; color: Theme.surface_container
                Image { anchors.fill: parent; source: "art/pear-idle.svg" }
                Image {
                    anchors.fill: parent
                    source: root.player?.trackArtUrl || ""
                    visible: status === Image.Ready
                    asynchronous: true; sourceSize: Qt.size(130,130)
                    fillMode: Image.PreserveAspectCrop
                }
            }
            ColumnLayout {
                Layout.fillWidth: true; spacing: 2
                Text {
                    Layout.fillWidth: true
                    text: root.player?.trackTitle || "YT Music – Pear"
                    font.family: Theme.fontFamily; font.pixelSize: 21; font.weight: Font.DemiBold
                    color: Theme.on_background; elide: Text.ElideRight
                }
                Text {
                    Layout.fillWidth: true
                    text: root.player ? (root.player.trackArtist || root.player.trackAlbum || (root.player.isPlaying ? "Playing" : "Paused")) : "Offline"
                    color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 13; elide: Text.ElideRight
                }
            }
            PanelButton { glyph: "󰑐"; label: "Refresh library"; enabled: !refreshProcess.running; onClicked: root.refreshData(true) }
            PanelButton { glyph: "󰅖"; label: "Close player"; onClicked: root.close() }
        }
        Rectangle {
            Layout.fillWidth: true; Layout.preferredHeight: 54
            radius: 16; color: "#2b2b40"
            RowLayout {
                anchors.centerIn: parent; spacing: 13
                PanelButton { glyph: "󰒝"; label: "Shuffle"; selected: root.player?.shuffle ?? false; enabled: !!root.player && root.player.shuffleSupported; onClicked: root.player.shuffle = !root.player.shuffle }
                PanelButton { glyph: "󰒮"; label: "Previous"; enabled: !!root.player && root.player.canGoPrevious; onClicked: root.previous() }
                PanelButton { glyph: "󰓕"; label: "Back 10 seconds"; enabled: root.timed && root.player.canSeek; onClicked: root.skipBy(-10) }
                PanelButton { glyph: root.player?.isPlaying ? "󰏤" : "󰐊"; label: root.player?.isPlaying ? "Pause" : "Play"; size: 43; prominent: true; enabled: !!root.player && root.player.canTogglePlaying; onClicked: root.togglePlaying() }
                PanelButton { glyph: "󰑟"; label: "Forward 10 seconds"; enabled: root.timed && root.player.canSeek; onClicked: root.skipBy(10) }
                PanelButton { glyph: "󰒭"; label: "Next"; enabled: !!root.player && root.player.canGoNext; onClicked: root.next() }
                PanelButton { glyph: "󰑘"; label: "Repeat one"; selected: root.repeatOne; enabled: !!root.player && root.player.loopSupported; onClicked: root.toggleRepeat() }
            }
        }
        RowLayout {
            Layout.fillWidth: true; spacing: 8
            Text { text: root.timed ? root.stamp(seek.pressed ? seek.value : root.player.position) : "–:––"; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 12 }
            PanelSlider {
                id: seek
                Layout.fillWidth: true
                enabled: root.timed && root.player.canSeek
                from: 0; to: root.timed ? root.player.length : 1
                value: root.timed ? root.player.position : 0
                Accessible.name: "Track position"
                onMoved: if (!pressed && enabled) root.player.position = value
                onPressedChanged: if (!pressed && enabled) root.player.position = value
            }
            Text { text: root.timed ? root.stamp(root.player.length) : "–:––"; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 12 }
        }
        RowLayout {
            Layout.fillWidth: true; spacing: 7
            Text { text: "󰕾"; color: Theme.muted; font.family: "FiraCode Nerd Font"; font.pixelSize: 17 }
            PanelSlider {
                Layout.preferredWidth: 116
                enabled: !!root.player && root.player.volumeSupported
                from: 0; to: 1; value: enabled ? root.player.volume : 0
                Accessible.name: "Player volume"
                onMoved: root.setVolume(value)
            }
            Text { text: root.player?.volumeSupported ? Math.round(root.player.volume * 100) + "%" : "—"; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 12 }
            Item { Layout.fillWidth: true }
            Text { text: root.helperStatus || ""; color: Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 11; elide: Text.ElideRight; Layout.maximumWidth: 245 }
        }
        Rectangle {
            Layout.fillWidth: true; Layout.preferredHeight: 37
            radius: 13; color: "#262639"
            RowLayout {
                anchors.fill: parent; anchors.margins: 3; spacing: 4
                Repeater {
                    model: ["Speed Dial", "Playlists", "Search"]
                    Button {
                        required property string modelData
                        required property int index
                        Layout.fillWidth: true; Layout.fillHeight: true
                        text: modelData
                        onClicked: { root.currentTab = index; if (index === 2) Qt.callLater(searchField.forceActiveFocus) }
                        background: Rectangle { radius: 10; color: root.currentTab === parent.index ? "#50435f" : (parent.hovered ? Theme.hover : "transparent") }
                        contentItem: Text { text: parent.text; color: root.currentTab === parent.index ? "#e5d6ff" : Theme.muted; font.family: Theme.fontFamily; font.pixelSize: 13; font.weight: Font.DemiBold; horizontalAlignment: Text.AlignHCenter; verticalAlignment: Text.AlignVCenter }
                    }
                }
            }
        }
        Item {
            visible: root.currentTab === 0
            Layout.fillWidth: true; Layout.fillHeight: true
            ListView {
                id: albums
                anchors.fill: parent
                anchors.rightMargin: count > 5 ? 31 : 0
                clip: true; orientation: ListView.Horizontal; spacing: 8
                boundsBehavior: Flickable.StopAtBounds
                model: root.speedTiles
                delegate: Item {
                    required property var modelData
                    id: tile
                    width: 92; height: albums.height
                    ClippingRectangle {
                        width: parent.width; height: Math.max(22,Math.min(width,parent.height-27))
                        radius: 10; color: "#38354b"
                        Image { anchors.fill: parent; source: modelData.thumbnail || ""; asynchronous: true; fillMode: Image.PreserveAspectCrop }
                        Text { anchors.centerIn: parent; visible: !tile.modelData.thumbnail; text: tile.modelData.random ? "󰒝" : "󰝚"; color: Theme.primary; font.family: "FiraCode Nerd Font"; font.pixelSize: 28 }
                    }
                    Text { y: Math.min(92,parent.height-27)+4; width: parent.width; text: tile.modelData.title || "Untitled"; color: Theme.on_background; font.pixelSize: 11; font.weight: Font.Medium; font.family: Theme.fontFamily; elide: Text.ElideRight }
                    MouseArea { anchors.fill: parent; enabled: !!root.player && tile.modelData.playable !== false; cursorShape: Qt.PointingHandCursor; onClicked: root.resolveEntry(tile.modelData) }
                }
            }
            PanelButton {
                anchors.right: parent.right; anchors.verticalCenter: parent.verticalCenter
                visible: albums.contentWidth > albums.width
                size: 26; glyph: albums.atXEnd ? "󰅁" : "󰅂"; label: albums.atXEnd ? "First covers" : "More covers"
                onClicked: if (albums.atXEnd) albums.positionViewAtBeginning(); else albums.contentX = Math.min(albums.contentWidth-albums.width,albums.contentX+albums.width*.8)
            }
            Text { anchors.centerIn: parent; visible: !albums.count; text: refreshProcess.running ? "Syncing Speed Dial…" : "No cached Speed Dial tracks"; font.family: Theme.fontFamily; color: Theme.muted; font.pixelSize: 13 }
        }
        ColumnLayout {
            visible: root.currentTab !== 0
            Layout.fillWidth: true; Layout.fillHeight: true; spacing: 5
            RowLayout {
                visible: root.currentTab === 2; Layout.fillWidth: true
                TextField {
                    id: searchField; Layout.fillWidth: true
                    color: Theme.on_background; placeholderTextColor: Theme.muted
                    placeholderText: "Search YouTube Music"; font.family: Theme.fontFamily
                    background: Rectangle { color: Theme.surface_container_high; radius: 9; border.color: searchField.activeFocus ? Theme.primary : Theme.edge }
                    text: root.searchQuery; onTextEdited: root.searchQuery = text
                    onAccepted: root.runSearch()
                }
                PanelButton { glyph: "󰍉"; label: "Search"; enabled: !!root.searchQuery.trim() && !searchProcess.running; onClicked: root.runSearch() }
            }
            ListView {
                id: entries; Layout.fillWidth: true; Layout.fillHeight: true; clip: true; spacing: 3
                model: root.currentTab === 1 ? root.playlists : root.searchResults
                ScrollBar.vertical: ScrollBar {}
                delegate: Rectangle {
                    id: entry; required property var modelData
                    width: entries.width; height: 39; radius: 9; color: hot.containsMouse ? Theme.hover : Theme.surface_container
                    RowLayout {
                        anchors.fill: parent; anchors.margins: 4; spacing: 8
                        ClippingRectangle {
                            Layout.preferredWidth: 30; Layout.preferredHeight: 30; radius: 5; color: Theme.surface_container_high
                            Image { anchors.fill: parent; source: entry.modelData.thumbnail || ""; fillMode: Image.PreserveAspectCrop; asynchronous: true }
                        }
                        ColumnLayout {
                            Layout.fillWidth: true; spacing: 0
                            Text { Layout.fillWidth: true; text: entry.modelData.title || "Untitled"; font.family: Theme.fontFamily; font.pixelSize: 12; color: Theme.on_background; elide: Text.ElideRight }
                            Text { Layout.fillWidth: true; text: entry.modelData.subtitle || ""; font.family: Theme.fontFamily; font.pixelSize: 10; color: Theme.muted; elide: Text.ElideRight }
                        }
                        Text { text: entry.modelData.result_type || ""; font.family: Theme.fontFamily; font.pixelSize: 10; color: Theme.primary }
                    }
                    MouseArea { id: hot; anchors.fill: parent; hoverEnabled: true; enabled: !!root.player && entry.modelData.playable !== false; cursorShape: Qt.PointingHandCursor; onClicked: root.resolveEntry(entry.modelData) }
                }
                Text { anchors.centerIn: parent; visible: !entries.count; text: root.currentTab === 1 ? "No cached playlists" : (searchProcess.running ? "Searching…" : (root.searchQuery.trim() ? "No results" : "Enter a search above")); font.family: Theme.fontFamily; color: Theme.muted; font.pixelSize: 12 }
            }
        }
        Text { visible: !!root.lastError; Layout.fillWidth: true; maximumLineCount: 2; wrapMode: Text.Wrap; elide: Text.ElideRight; text: root.lastError; color: "#e5b3b0"; font.family: Theme.fontFamily; font.pixelSize: 11 }
    }

    FileView {
        id: dataFile
        path: root.cachePath
        preload: true
        watchChanges: true
        printErrors: false

        onLoaded: root.parseCache()
        onFileChanged: reload()
    }

    Process {
        id: refreshProcess

        stdout: StdioCollector {
            onStreamFinished: {
                const message = text.trim()
                if (message.length > 0)
                    root.helperStatus = message
            }
        }

        stderr: StdioCollector {
            onStreamFinished: {
                const message = text.trim()
                if (message.length > 0)
                    root.lastError = message
            }
        }

        onExited: (exitCode, exitStatus) => {
            if (exitCode === 0) {
                root.lastError = ""
                dataFile.reload()
            } else if (root.lastError.length === 0) {
                root.lastError = "YT Music sync failed."
            }
        }
    }

    Process {
        id: searchProcess

        stdout: StdioCollector {
            onStreamFinished: {
                const raw = text.trim()
                if (raw.length === 0) {
                    root.searchResults = []
                    return
                }

                try {
                    root.searchResults = JSON.parse(raw)
                    root.lastError = ""
                } catch (e) {
                    root.searchResults = []
                    root.lastError = "Could not parse search results: " + e
                }
            }
        }

        stderr: StdioCollector {
            onStreamFinished: {
                const message = text.trim()
                if (message.length > 0)
                    root.lastError = message
            }
        }

        onExited: (exitCode, exitStatus) => {
            if (exitCode !== 0 && root.lastError.length === 0)
                root.lastError = "YT Music search failed."
        }
    }

    Process {
        id: resolveProcess

        stdout: StdioCollector {
            onStreamFinished: {
                const message = text.trim()
                if (message.length > 0)
                    root.helperStatus = message
            }
        }

        stderr: StdioCollector {
            onStreamFinished: {
                const message = text.trim()
                if (message.length > 0)
                    root.lastError = message
            }
        }

        onExited: (exitCode, exitStatus) => {
            if (exitCode === 0) {
                root.lastError = ""
                root.isOpen = false
            } else if (root.lastError.length === 0) {
                root.lastError = "Pear could not load that item."
            }
        }
    }
}
