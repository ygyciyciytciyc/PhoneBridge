import Quickshell
import Quickshell.Io
import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

Item {
    id: root

    property bool stopwatchRunning: false
    property int elapsedSeconds: 0

    property bool focused: false
    function activate(): void { toggle() }

    implicitWidth: contentRow.implicitWidth
    implicitHeight: 30
    Rectangle {
        anchors.fill: parent
        radius: 7
        color: hover.hovered || root.focused ? Theme.hover : "transparent"
        border.width: root.focused ? 1 : 0
        border.color: Theme.primary
    }
    HoverHandler { id: hover }

    function pad2(value): string {
        return String(value).padStart(2, "0")
    }

    function formattedTime(): string {
        let total = Math.max(0, elapsedSeconds)

        const hours = Math.floor(total / 3600)
        total %= 3600

        const minutes = Math.floor(total / 60)
        const seconds = total % 60

        return (
            hours + "h " +
            pad2(minutes) + "m " +
            pad2(seconds) + "s"
        )
    }

    function applyState(raw): void {
        try {
            const text = raw.trim()

            if (text.length === 0)
                return

            const state = JSON.parse(text)

            stopwatchRunning = Boolean(state.running)
            elapsedSeconds = Number(state.elapsed || 0)

        } catch (error) {
            console.warn(
                "PersistentStopwatch:",
                error
            )
        }
    }

    function refresh(): void {
        if (
            !statusProcess.running &&
            !toggleProcess.running
        ) {
            statusProcess.running = true
        }
    }

    function toggle(): void {
        if (
            !toggleProcess.running &&
            !statusProcess.running
        ) {
            toggleProcess.running = true
        }
    }


    // Read current saved state
    Process {
        id: statusProcess

        command: [
            Quickshell.shellPath("StatusbarApp/helpers/persistent-stopwatch"),
            "status"
        ]

        running: true

        stdout: StdioCollector {
            onStreamFinished: {
                root.applyState(this.text)
            }
        }
    }


    // Toggle running / paused state
    Process {
        id: toggleProcess

        command: [
            Quickshell.shellPath("StatusbarApp/helpers/persistent-stopwatch"),
            "toggle"
        ]

        running: false

        stdout: StdioCollector {
            onStreamFinished: {
                root.applyState(this.text)
            }
        }
    }


    // Refresh display once per second.
    //
    // The actual authoritative time is kept by the
    // Python backend, not by this QML timer.
    Timer {
        interval: 1000
        running: true
        repeat: true

        onTriggered: root.refresh()
    }


    RowLayout {
        id: contentRow

        anchors.centerIn: parent

        spacing: 3

        Text {
            text: root.stopwatchRunning
                ? "Ⅱ"
                : "▶"

            color: Theme.on_background
            font.family: Theme.fontFamily
            font.pixelSize: 12
            font.weight: Font.DemiBold
            font.features: { "tnum": 1 }
        }

        Text {
            text: root.formattedTime()

            color: Theme.on_background
            font.family: Theme.fontFamily
            font.pixelSize: 12
            font.weight: Font.DemiBold
            font.features: { "tnum": 1 }
        }
    }


    MouseArea {
        anchors.fill: parent

        cursorShape: Qt.PointingHandCursor

        onClicked: root.toggle()
    }
}
