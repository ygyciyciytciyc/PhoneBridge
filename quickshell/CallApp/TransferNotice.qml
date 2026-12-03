import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import qs.StatusbarApp.BarTheme

ColumnLayout {
    id: notice
    required property LivePhoneBridge live
    signal openSharing()
    readonly property var transfer: live.shareState
    readonly property string phase: transfer.phase || ""
    readonly property bool active: phase === "Sending" || phase === "Receiving"
    readonly property bool complete: phase === "Sent" || phase === "Received"
    readonly property real done: Math.max(0, Number(transfer.transferredBytes ?? transfer.bytes ?? 0))
    readonly property real total: Number(transfer.totalBytes ?? -1)
    readonly property int percent: total > 0 ? Math.min(100, Math.floor(100 * done / total)) : -1
    readonly property string count: transfer.fileCount === 1 ? "1 file" : transfer.fileCount > 1 ? transfer.fileCount + " files" : "files"
    readonly property string heading: active || complete ? phase + " " + count :
                                      phase === "Cancelled" ? "Transfer cancelled" :
                                      phase === "Unavailable" ? "Transfer unavailable" : "Transfer failed"
    readonly property color accent: active ? Theme.primary : complete ? Theme.mint : Theme.muted
    readonly property string metrics: [transfer.method, size(done) + (active && total >= 0 ? " / " + size(total) : ""),
                                       active ? measure(transfer.bitsPerSecond, ["bit/s", "kbit/s", "Mbit/s", "Gbit/s"]) : ""].filter(Boolean).join(" · ")
    property bool showing: false
    property string lastPhase: ""
    visible: showing
    spacing: 6

    // The daemon includes its last result in every snapshot. Announce a terminal
    // transition once, and only after observing this subscription's initial state.
    function updatePhase() {
        const next = phase
        if (next === lastPhase) return
        expiry.stop()
        if (next === "Sending" || next === "Receiving") {
            showing = true
        } else {
            showing = !!lastPhase && ["Sent", "Received", "Cancelled", "Failed", "Unavailable"].includes(next)
            if (showing) expiry.start()
        }
        lastPhase = next
    }
    onPhaseChanged: updatePhase()
    Component.onCompleted: updatePhase()
    Timer { id: expiry; interval: 7000; onTriggered: notice.showing = false }

    function measure(value, units) {
        let n = Math.max(0, Number(value) || 0), i = 0
        while (n >= 1000 && i < units.length - 1) { n /= 1000; ++i }
        return n.toLocaleString(Qt.locale(), "f", i && n < 100 ? 1 : 0) + " " + units[i]
    }
    function size(n) { return measure(n, ["B", "kB", "MB", "GB", "TB"]) }

    RowLayout {
        Layout.fillWidth: true
        CallIcon { symbol: "switch"; ink: notice.accent; Layout.preferredWidth: 18; Layout.preferredHeight: 18 }
        PhoneText { Layout.fillWidth: true; text: notice.heading; font.pixelSize: 16; font.weight: Font.DemiBold }
        PhoneText { visible: notice.active && notice.percent >= 0; text: notice.percent + "%"; color: notice.accent }
    }
    PhoneText {
        Layout.fillWidth: true
        visible: !!text
        text: notice.transfer.message || ""
        wrapMode: Text.Wrap
        maximumLineCount: 2
    }
    ProgressBar {
        id: progress
        Layout.fillWidth: true
        Layout.preferredHeight: 6
        padding: 0
        visible: notice.active
        indeterminate: notice.percent < 0
        from: 0; to: 100; value: Math.max(0, notice.percent)
        background: Rectangle { radius: 3; color: Theme.surface_container_high }
        contentItem: Item {
            Rectangle {
                property real sweep: 0
                width: parent.width * (progress.indeterminate ? 0.28 : progress.position)
                height: parent.height; radius: 3; color: notice.accent
                x: progress.indeterminate ? sweep * (parent.width - width) : 0
                SequentialAnimation on sweep {
                    running: progress.indeterminate && progress.visible
                    loops: Animation.Infinite
                    NumberAnimation { from: 0; to: 1; duration: 850; easing.type: Easing.InOutSine }
                    NumberAnimation { from: 1; to: 0; duration: 850; easing.type: Easing.InOutSine }
                }
            }
        }
        Accessible.name: "File transfer progress"
    }
    PhoneText {
        Layout.fillWidth: true; color: Theme.muted; font.pixelSize: 12
        wrapMode: Text.Wrap
        visible: notice.active || notice.complete
        text: notice.metrics
    }
    RowLayout {
        Layout.fillWidth: true
        CallButton { text: "Open sharing"; symbol: "switch"; implicitHeight: 28; onClicked: notice.openSharing() }
        CallButton {
            text: "Cancel"; implicitHeight: 28
            visible: notice.phase === "Sending" && notice.transfer.canCancel === true
            onClicked: notice.live.send({op: "files.cancelSend"})
        }
        Item { Layout.fillWidth: true }
        CallButton {
            symbol: "close"; accessibleLabel: "Dismiss transfer notification"; implicitWidth: 28; implicitHeight: 28
            onClicked: notice.showing = false
        }
    }
}
