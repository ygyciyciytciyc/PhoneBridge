import Quickshell
import Quickshell.Services.Mpris
import QtQuick
import Quickshell.Widgets
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

// Compact YouTube Music module for StatusbarWindow.
// Put this file next to ClockModule.qml / VolumeModule.qml.
Item {
    id: root

    // Used by StatusbarWindow keyboard navigation.
    property bool focused: false

    readonly property string homeDir: Quickshell.env("HOME")
    readonly property string xdgDataHome:
        Quickshell.env("XDG_DATA_HOME")
            || (homeDir + "/.local/share")
    readonly property string helperPath:
        xdgDataHome + "/quickshell-ytmusic/ytmusic_data.py"
    readonly property string pythonBinary:
        xdgDataHome + "/quickshell-ytmusic/venv/bin/python"

    readonly property var player: {
        const players = Mpris.players.values
        for (let i = 0; i < players.length; ++i) {
            const p = players[i]
            const key = (
                (p.dbusName || "") + " " +
                (p.identity || "") + " " +
                (p.desktopEntry || "")
            ).toLowerCase()

            if (key.includes("youtubemusic")
                    || key.includes("youtube music")
                    || key.includes("youtube-music"))
                return p
        }
        return null
    }

    readonly property bool repeatOne:
        player !== null
        && player.loopSupported
        && player.loopState === MprisLoopState.Track

    function activate(): void {
        popup.toggle()
    }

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
        pearControl("next")
    }

    function toggleRepeat(): void {
        pearControl("toggle-repeat-one")
    }

    property bool compact: false
    readonly property bool popupOpen: popup.isOpen
    readonly property bool hasPosition: !!player && player.lengthSupported
        && player.positionSupported && player.length > 0
    readonly property real progress: hasPosition ? Math.max(0, Math.min(1, player.position / player.length)) : 0
    implicitWidth: compact ? 218 : 278
    implicitHeight: 44

    Timer {
        interval: 1000
        repeat: true
        running: root.visible && root.hasPosition && root.player.isPlaying
        onTriggered: root.player.positionChanged()
    }
    Rectangle {
        anchors.fill: parent
        radius: 12
        color: songMouse.containsMouse ? Theme.hover : "transparent"
        border.width: root.focused ? 1 : 0
        border.color: Theme.primary
    }
    RowLayout {
        anchors.fill: parent
        anchors.leftMargin: root.compact ? 4 : 9
        anchors.rightMargin: root.compact ? 3 : 7
        anchors.bottomMargin: 3
        spacing: root.compact ? 1 : 4
        Item {
            id: song
            Layout.fillWidth: true
            Layout.fillHeight: true
            ClippingRectangle {
                id: cover
                width: root.compact ? 30 : 35
                height: width
                anchors.left: parent.left
                anchors.verticalCenter: parent.verticalCenter
                radius: 6
                color: Theme.surface_container
                Image { anchors.fill: parent; source: "art/pear-idle.svg" }
                Image {
                    anchors.fill: parent
                    source: root.player?.trackArtUrl ?? ""
                    visible: status === Image.Ready
                    asynchronous: true
                    sourceSize: Qt.size(88, 88)
                    fillMode: Image.PreserveAspectCrop
                }
            }
            Column {
                anchors.left: cover.right
                anchors.leftMargin: root.compact ? 6 : 9
                anchors.right: parent.right
                anchors.verticalCenter: parent.verticalCenter
                spacing: 0
                Text {
                    width: parent.width
                    text: root.player?.trackTitle || "YT Music – Pear"
                    color: Theme.on_background
                    font.family: Theme.fontFamily
                    font.weight: Font.DemiBold
                    font.pixelSize: 13
                    elide: Text.ElideRight
                }
                Text {
                    width: parent.width
                    text: root.player ? (root.player.trackArtist || (root.player.isPlaying ? "Playing" : "Paused")) : "Offline"
                    color: Theme.muted
                    font.family: Theme.fontFamily
                    font.pixelSize: 11
                    elide: Text.ElideRight
                }
            }
            MouseArea {
                id: songMouse
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: Qt.PointingHandCursor
                onClicked: root.activate()
            }
        }
        TransportButton { compact: root.compact; glyph: "󰒮"; label: "Previous"; available: !!root.player && root.player.canGoPrevious; onPressed: root.previous() }
        TransportButton {
            compact: root.compact
            mainControl: true
            glyph: root.player?.isPlaying ? "󰏤" : "󰐊"
            label: root.player?.isPlaying ? "Pause" : "Play"
            available: !!root.player && root.player.canTogglePlaying
            onPressed: root.togglePlaying()
        }
        TransportButton { compact: root.compact; glyph: "󰒭"; label: "Next"; available: !!root.player && root.player.canGoNext; onPressed: root.next() }
        TransportButton {
            compact: root.compact
            glyph: "󰑘"
            label: "Repeat one"
            available: !!root.player && root.player.loopSupported
            highlighted: root.repeatOne
            onPressed: root.toggleRepeat()
        }
    }
    Rectangle {
        anchors.left: parent.left
        anchors.leftMargin: root.compact ? 41 : 53
        anchors.right: parent.right
        anchors.rightMargin: 10
        anchors.bottom: parent.bottom
        anchors.bottomMargin: 1
        height: 2
        radius: 1
        color: "#57536c"
        Rectangle {
            width: parent.width * root.progress
            height: parent.height
            radius: 1
            color: Theme.primary
        }
    }
    YtMusicPopup { id: popup; player: root.player }
}
