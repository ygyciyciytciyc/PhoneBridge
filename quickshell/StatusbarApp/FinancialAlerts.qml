import QtQuick
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme
import Quickshell
import Quickshell.Io

Item {
    id: root

    // Drop this component directly into the Row/RowLayout that owns your bar.
    implicitHeight: 32
    implicitWidth: Math.min(190, statusText.implicitWidth + remaining.implicitWidth + 40)

    property var state: ({
        mode: "market",
        headline: "US equities",
        detail: "Starting alert bridge…",
        meta: "",
        url: "",
        market: ({ label: "US equities", countdown: "" }),
        upcoming: []
    })
    property bool bridgeOnline: false

    function statusLabel() {
        if (!bridgeOnline)
            return "Finance offline"

        if (state.mode === "alert") {
            const headline = (state.headline || "Financial alert").trim()
            const words = headline.split(/\s+/)
            return words.slice(0, 2).join(" ")
        }

        const market = state.market || {}
        const label = market.label || state.headline || "US equities"
        const cd = market.countdown || ""
        return cd ? `${label} · ${cd}` : label
    }

    function refresh() {
        if (!stateProc.running)
            stateProc.running = true
    }

    Process {
        id: stateProc
        command: ["curl", "-fsS", "--max-time", "1", "http://127.0.0.1:8765/state"]
        running: true

        stdout: StdioCollector {
            onStreamFinished: {
                const raw = this.text.trim()
                if (!raw.length)
                    return

                try {
                    root.state = JSON.parse(raw)
                    root.bridgeOnline = true
                } catch (e) {
                    console.warn("FinancialAlerts: bad bridge JSON:", e)
                }
            }
        }

        onExited: (exitCode, exitStatus) => {
            if (exitCode !== 0)
                root.bridgeOnline = false
        }
    }

    Timer {
        interval: 2000
        running: true
        repeat: true
        onTriggered: root.refresh()
    }

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(parent.width, labelRow.width + 12)
        height: 25
        radius: 12
        color: "#45384159"
    }
    RowLayout {
        id: labelRow
        anchors.centerIn: parent
        width: Math.min(parent.width - 8, statusText.implicitWidth + remaining.implicitWidth + 32)
        spacing: 5
        Item {
            id: chart
            Layout.preferredWidth: 17
            Layout.preferredHeight: 17
            Row {
                anchors.horizontalCenter: parent.horizontalCenter
                anchors.verticalCenter: parent.verticalCenter
                height: 14
                spacing: 1
                Repeater {
                    model: [6, 10, 14]
                    Rectangle {
                        required property int modelData
                        anchors.bottom: parent.bottom
                        width: 4
                        height: modelData
                        radius: 1.4
                        color: "transparent"
                        border.color: root.state.mode === "alert" ? "#ffac98" : Theme.on_background
                    }
                }
            }
        }
        Text {
            id: statusText
            Layout.fillWidth: true
            text: root.bridgeOnline && root.state.mode !== "alert"
                ? (root.state.market?.label || root.state.headline || "US equities") : root.statusLabel()
            color: Theme.on_background
            font.family: Theme.fontFamily
            font.weight: Font.DemiBold
            font.pixelSize: 12
            elide: Text.ElideRight
            horizontalAlignment: Text.AlignHCenter
        }
        Text {
            id: remaining
            visible: text.length > 0
            text: root.bridgeOnline && root.state.mode !== "alert" && root.state.market?.countdown
                ? "· " + root.state.market.countdown : ""
            color: Theme.sky
            font.family: Theme.fontFamily
            font.weight: Font.Bold
            font.pixelSize: 13
            font.features: { "tnum": 1 }
        }
    }
}
