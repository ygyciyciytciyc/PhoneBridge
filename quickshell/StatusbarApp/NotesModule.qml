import Quickshell
import Quickshell.Io
import QtQuick
import QtQuick.Layouts
import QtQuick.Effects
import qs.StatusbarApp.BarTheme
import "notes"

Rectangle {
    id: root

    // StatusbarWindow keyboard-navigation contract.
    property bool focused: false
    property bool menuOpen: false

    property var countdownData: ({})
    property var remindersData: []
    property double nowMs: Date.now()

    // A command result temporarily owns the Notes slot. When it expires the
    // slot automatically falls back to the next active reminder/countdown or
    // the normal note icon.
    property string transientStatus: ""
    property bool transientOk: true
    property bool transientBusy: false

    readonly property double countdownTargetMs: {
        const target = Number(root.countdownData.target || root.countdownData.start || 0)
        return target > 0 ? target * 1000 : 0
    }
    readonly property bool countdownActive:
        root.countdownTargetMs > root.nowMs

    readonly property var nextReminder: {
        const rows = root.remindersData || []
        let best = null
        for (let i = 0; i < rows.length; ++i) {
            const r = rows[i]
            if (!r)
                continue
            // A reminder keeps the event visible until the event itself starts.
            // The notification may already have fired; that should not make the
            // useful event countdown disappear from the Notes slot.
            const start = Number(r.start || 0) * 1000
            if (start <= root.nowMs)
                continue
            if (best === null || Number(best.start || 0) > Number(r.start || 0))
                best = r
        }
        return best
    }
    readonly property double reminderTargetMs:
        root.nextReminder ? Number(root.nextReminder.start || 0) * 1000 : 0
    readonly property bool reminderActive:
        root.reminderTargetMs > root.nowMs

    // Show whichever event/countdown target arrives first. Reminder offsets
    // control when the melody/notification fires; the bar keeps counting down
    // to the actual event start, which is more useful after the reminder fires.
    readonly property bool useReminder:
        root.reminderActive
        && (!root.countdownActive || root.reminderTargetMs <= root.countdownTargetMs)
    readonly property bool timerActive:
        root.countdownActive || root.reminderActive
    readonly property double timerTargetMs:
        root.useReminder ? root.reminderTargetMs : root.countdownTargetMs
    readonly property string timerLabel: {
        if (root.useReminder)
            return root.nextReminder && root.nextReminder.summary
                ? String(root.nextReminder.summary)
                : "reminder"
        if (root.countdownData && root.countdownData.summary)
            return String(root.countdownData.summary)
        return "countdown"
    }
    readonly property string mode:
        root.transientStatus.length > 0 ? "status"
        : (root.timerActive ? "timer" : "icon")

    readonly property bool active:
        mouse.containsMouse || root.focused || root.menuOpen

    implicitWidth: {
        if (root.mode === "icon")
            return 30
        if (root.mode === "status")
            return Math.min(220, Math.max(72, statusText.implicitWidth + 18))
        return Math.min(220,
            Math.max(96, timerName.implicitWidth + timerClock.implicitWidth + 27))
    }
    implicitHeight: 30
    radius: root.mode === "icon" ? 15 : 8
    color: root.active ? Theme.primary : "transparent"

    Behavior on color {
        ColorAnimation { duration: 250; easing.type: Easing.OutQuint }
    }

    function activate(): void {
        root.menuOpen = !root.menuOpen
    }

    function pad2(n) {
        return n < 10 ? "0" + n : "" + n
    }

    function remainingText(targetMs) {
        let total = Math.max(0, Math.floor((targetMs - root.nowMs) / 1000))
        const days = Math.floor(total / 86400)
        total %= 86400
        const hours = Math.floor(total / 3600)
        total %= 3600
        const minutes = Math.floor(total / 60)
        const seconds = total % 60
        if (days > 0)
            return days + "d " + pad2(hours) + ":" + pad2(minutes)
        return pad2(hours) + ":" + pad2(minutes) + ":" + pad2(seconds)
    }

    function readCountdown() {
        const raw = countdownFile.text().trim()
        if (raw.length === 0) {
            root.countdownData = ({})
            return
        }
        try {
            const parsed = JSON.parse(raw)
            root.countdownData = parsed && typeof parsed === "object" ? parsed : ({})
        } catch (e) {
            console.warn("notes countdown: invalid countdown.json:", e)
            root.countdownData = ({})
        }
    }

    function readReminders() {
        const raw = remindersFile.text().trim()
        if (raw.length === 0) {
            root.remindersData = []
            return
        }
        try {
            const parsed = JSON.parse(raw)
            root.remindersData = Array.isArray(parsed) ? parsed : []
        } catch (e) {
            console.warn("notes reminders: invalid reminders.json:", e)
            root.remindersData = []
        }
    }

    function showCommandStarted(commandLine) {
        root.transientOk = true
        root.transientBusy = true
        root.transientStatus = "… running"
        resultTimer.stop()
    }

    function showCommandResult(ok, message) {
        root.transientOk = ok
        root.transientBusy = false
        const msg = (message || (ok ? "command successful" : "command failed")).trim()
        root.transientStatus = (ok ? "✓ " : "! ") + msg
        resultTimer.restart()
        // Commands can create countdown/reminder state. Reload immediately so
        // the correct state is waiting underneath the 10-second result banner.
        countdownFile.reload()
        remindersFile.reload()
    }

    Timer {
        id: resultTimer
        interval: 10000
        repeat: false
        onTriggered: root.transientStatus = ""
    }

    FileView {
        id: countdownFile
        path: Quickshell.env("HOME")
            + "/.local/share/ml4w-notes/integrations/countdown.json"
        blockLoading: true
        printErrors: false
        onLoaded: root.readCountdown()
        onLoadFailed: root.countdownData = ({})
    }

    FileView {
        id: remindersFile
        path: Quickshell.env("HOME")
            + "/.local/share/ml4w-notes/integrations/reminders.json"
        blockLoading: true
        printErrors: false
        onLoaded: root.readReminders()
        onLoadFailed: root.remindersData = []
    }

    SystemClock {
        id: wallClock
        precision: SystemClock.Seconds
        onDateChanged: {
            root.nowMs = date.getTime()
            if (seconds % 5 === 0) {
                countdownFile.reload()
                remindersFile.reload()
            }
        }
    }

    Component.onCompleted: {
        countdownFile.reload()
        remindersFile.reload()
    }

    Image {
        anchors.centerIn: parent
        visible: root.mode === "icon"
        source: "notes/note.svg"
        width: 18
        height: 18
        sourceSize.width: 18
        sourceSize.height: 18
        fillMode: Image.PreserveAspectFit
        layer.enabled: true
        layer.effect: MultiEffect {
            colorization: 1.0
            colorizationColor: root.active ? Theme.background : Theme.on_background
            Behavior on colorizationColor {
                ColorAnimation { duration: 250; easing.type: Easing.OutQuint }
            }
        }
    }

    Text {
        id: statusText
        anchors.centerIn: parent
        visible: root.mode === "status"
        width: Math.max(1, root.width - 14)
        text: root.transientStatus
        color: root.active ? Theme.background
            : (root.transientOk ? Theme.primary : Theme.on_background)
        font.family: Theme.fontFamily
        font.pixelSize: 12
        font.bold: true
        elide: Text.ElideRight
        horizontalAlignment: Text.AlignHCenter
    }

    RowLayout {
        anchors.centerIn: parent
        visible: root.mode === "timer"
        width: Math.max(1, root.width - 14)
        spacing: 7

        Text {
            id: timerName
            Layout.fillWidth: true
            Layout.maximumWidth: 120
            text: (root.useReminder ? "R " : "") + root.timerLabel
            color: root.active ? Theme.background : Theme.primary
            font.family: Theme.fontFamily
            font.pixelSize: 12
            font.bold: true
            elide: Text.ElideRight
        }

        Text {
            id: timerClock
            Layout.alignment: Qt.AlignRight | Qt.AlignVCenter
            text: root.remainingText(root.timerTargetMs)
            color: root.active ? Theme.background : Theme.on_background
            font.family: Theme.fontFamily
            font.pixelSize: 12
            font.bold: true
        }
    }

    Rectangle {
        anchors.fill: parent
        anchors.margins: -3
        radius: root.mode === "icon" ? 17 : 10
        color: "transparent"
        border.width: 1
        border.color: Theme.primary
        opacity: root.focused ? 1 : 0
    }

    MouseArea {
        id: mouse
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: root.activate()
    }

    NotesPopup {
        id: popup
        anchorItem: root
        open: root.menuOpen
        onCloseRequested: root.menuOpen = false
        onCommandStarted: function(commandLine) {
            root.showCommandStarted(commandLine)
        }
        onCommandFinished: function(ok, message) {
            root.showCommandResult(ok, message)
        }
    }
}
