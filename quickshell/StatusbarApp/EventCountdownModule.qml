import Quickshell
import Quickshell.Io
import QtQuick
import qs.StatusbarApp.BarTheme

Item {
    id: root

    property double eventEpoch: 0
    property string countdown: ""

    readonly property bool collapsed: countdown.length === 0
    implicitWidth: countdownText.implicitWidth
    implicitHeight: countdownText.implicitHeight

    function updateCountdown(): void {
        if (eventEpoch <= 0) {
            countdown = ""
            return
        }

        let remaining = Math.max(
            0,
            Math.floor(eventEpoch - Date.now() / 1000)
        )

        const days = Math.floor(remaining / 86400)
        remaining %= 86400

        const hours = Math.floor(remaining / 3600)
        remaining %= 3600

        const minutes = Math.floor(remaining / 60)
        const seconds = remaining % 60

        countdown =
            days + "d " +
            String(hours).padStart(2, "0") + "h " +
            String(minutes).padStart(2, "0") + "m " +
            String(seconds).padStart(2, "0") + "s"
    }

    Process {
        id: eventProcess

        command: [
            Quickshell.shellPath("StatusbarApp/helpers/gnome-next-event")
        ]

        running: true

        stdout: StdioCollector {
            onStreamFinished: {
                try {
                    const data = JSON.parse(this.text.trim())

                    root.eventEpoch = Number(data.start || 0)
                    root.updateCountdown()
                } catch (error) {
                    console.warn(
                        "Event countdown:",
                        error
                    )
                }
            }
        }
    }

    Timer {
        interval: 1000
        running: true
        repeat: true

        onTriggered: root.updateCountdown()
    }

    Timer {
        interval: 60000
        running: true
        repeat: true

        onTriggered: {
            if (!eventProcess.running)
                eventProcess.running = true
        }
    }

    Text {
        id: countdownText

        anchors.centerIn: parent

        text: root.countdown
        color: Theme.on_background
        font.family: Theme.fontFamily
        font.pixelSize: 12
        font.weight: Font.DemiBold
            font.features: { "tnum": 1 }
    }
}
