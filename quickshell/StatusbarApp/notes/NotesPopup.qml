import Quickshell
import Quickshell.Hyprland
import Quickshell.Io
import QtQuick
import QtQuick.Layouts
import QtQuick.Controls
import qs.StatusbarApp.BarTheme

PopupWindow {
    id: popup

    required property Item anchorItem
    property bool open: false
    signal closeRequested()
    signal commandStarted(string commandLine)
    signal commandFinished(bool ok, string message)

    property bool helpOpen: false

    // Same footprint as the weather popup.
    implicitWidth: 720
    implicitHeight: 500
    color: "transparent"

    anchor.item: popup.anchorItem
    anchor.edges: Edges.Bottom
    anchor.gravity: Edges.Bottom
    anchor.margins.top: 10
    anchor.rect.x: popup.anchorItem.width / 2 - popup.width / 2
    anchor.adjustment: PopupAdjustment.SlideX | PopupAdjustment.FlipY

    visible: popup.open

    readonly property string notesPath:
        Quickshell.env("HOME") + "/.local/share/ml4w-notes/notes.txt"
    readonly property string commandHistoryPath:
        Quickshell.env("HOME")
            + "/.local/share/ml4w-notes/integrations/command-history.json"

    property bool pendingSession: false
    property bool internalEditorChange: false

    // Slash-command feedback is transient UI. A command is removed from the
    // editor + notes.txt only after the backend confirms it succeeded. Failed
    // commands remain visible so they can be corrected and retried.
    property string commandStatus: ""
    property bool commandStatusOk: true
    property bool commandStatusBusy: false

    // Exact editor range of the command currently being executed.
    property int pendingCommandStart: -1
    property string pendingCommandRaw: ""

    // Successful commands are removed from notes.txt but retained here for a
    // Fish-style history recall. The persisted cache is capped at 100 entries.
    property var commandHistory: []
    property var historyMatches: []
    property int historyIndex: -1
    property string historyDraft: ""
    property string historyPrefix: ""
    property bool historyNavigating: false
    property bool historyInternalEdit: false

    // Do not request the Hyprland keyboard grab in the same frame that the
    // popup surface becomes visible. On some Hyprland/Quickshell versions that
    // request can be silently ignored, leaving a TextEdit caret visible while
    // keyboard input continues going to the previously focused application.
    property bool focusGrabArmed: false

    // Calculator state.
    property string calcExpression: ""
    property string calcResult: "0"
    property real calcMemory: 0

    function pad2(n) {
        return n < 10 ? "0" + n : "" + n
    }

    function sessionStamp() {
        const d = new Date()
        return d.getFullYear() + "-"
            + pad2(d.getMonth() + 1) + "-"
            + pad2(d.getDate()) + " "
            + pad2(d.getHours()) + ":"
            + pad2(d.getMinutes()) + ":"
            + pad2(d.getSeconds())
    }

    function sessionDate() {
        const d = new Date()
        return d.getFullYear() + "-"
            + pad2(d.getMonth() + 1) + "-"
            + pad2(d.getDate())
    }

    function lastDividerDate(text) {
        // Find the newest saved divider without altering any historical notes.
        const re = /────\s+(\d{4}-\d{2}-\d{2})\s+\d{2}:\d{2}:\d{2}\s+────/g
        let match = null
        let newest = ""
        while ((match = re.exec(text || "")) !== null)
            newest = match[1]
        return newest
    }

    function showFreshSheet(cursorPos) {
        editor.cursorPosition = Math.max(0, Math.min(cursorPos, editor.length))
        editor.forceActiveFocus()

        // Give the real file one whole viewport of visual empty tail. This lets
        // the newest blank line sit at the top of the popup without writing a
        // screenful of newline characters into notes.txt.
        Qt.callLater(function() {
            if (!popup.visible)
                return

            const rect = editor.positionToRectangle(editor.cursorPosition)
            const maxY = Math.max(0, notesFlick.contentHeight - notesFlick.height)

            // Put the fresh caret a few pixels below the top. The timestamp
            // divider and every older note are immediately above the viewport.
            notesFlick.contentY = Math.max(
                0,
                Math.min(maxY, rect.y - 4)
            )

            Qt.callLater(function() {
                if (popup.visible)
                    editor.forceActiveFocus()
            })
        })
    }

    function finishNewSession(existingText) {
        const original = existingText || ""
        let next = original

        // Only create a timestamp divider when the calendar day changes.
        // Reopening Notes on the same day still starts at a clean virtual sheet
        // but does not spam notes.txt with another ──── time ──── marker.
        const newDay = lastDividerDate(original) !== sessionDate()

        if (next.length > 0 && !next.endsWith("\n"))
            next += "\n"

        if (newDay) {
            if (next.length > 0 && !next.endsWith("\n\n"))
                next += "\n"
            next += "──── " + sessionStamp() + " ────\n\n"
        } else if (next.length > 0 && !next.endsWith("\n\n")) {
            // Separate a same-day new sheet from the last typed block. If the
            // file already ends in a blank line, repeated open/close cycles add
            // nothing at all.
            next += "\n"
        }

        const freshCursor = next.length

        pendingSession = false
        internalEditorChange = true
        editor.text = next
        internalEditorChange = false

        if (next !== original)
            notesFile.setText(next)
        showFreshSheet(freshCursor)
    }

    function beginNewSession() {
        pendingSession = true
        notesFile.reload()
    }

    function currentLineBeforeCursor() {
        const pos = Math.max(0, editor.cursorPosition)
        const start = editor.text.lastIndexOf("\n", Math.max(0, pos - 1))
        return editor.text.slice(start + 1, pos)
    }

    function currentInputRange() {
        const pos = Math.max(0, editor.cursorPosition)
        const start = editor.text.lastIndexOf("\n", Math.max(0, pos - 1)) + 1
        let end = editor.text.indexOf("\n", pos)
        if (end < 0)
            end = editor.text.length
        return ({ "start": start, "end": end })
    }

    function onBottomInputLine() {
        const r = currentInputRange()
        return r.end === editor.text.length
    }

    function resetHistoryNavigation() {
        historyMatches = []
        historyIndex = -1
        historyDraft = ""
        historyPrefix = ""
        historyNavigating = false
    }

    function readCommandHistory() {
        const raw = commandHistoryFile.text().trim()
        if (raw.length === 0) {
            commandHistory = []
            resetHistoryNavigation()
            return
        }

        try {
            const parsed = JSON.parse(raw)
            if (!Array.isArray(parsed)) {
                commandHistory = []
            } else {
                let rows = []
                for (let i = 0; i < parsed.length; ++i) {
                    const value = String(parsed[i] || "").trim()
                    if (value.length > 0)
                        rows.push(value)
                }
                if (rows.length > 100)
                    rows = rows.slice(rows.length - 100)
                commandHistory = rows
            }
        } catch (e) {
            console.warn("notes command history: invalid JSON:", e)
            commandHistory = []
        }
        resetHistoryNavigation()
    }

    function writeCommandHistory(rows) {
        let next = rows || []
        if (next.length > 100)
            next = next.slice(next.length - 100)
        commandHistory = next
        commandHistoryFile.setText(JSON.stringify(next, null, 2) + "\n")
        resetHistoryNavigation()
    }

    function isDeleteHistoryCommand(commandLine) {
        return /^(?:\(\)\s*)?\/delete\s+(?:cash|cache)$/i
            .test((commandLine || "").trim())
    }

    function rememberSuccessfulCommand(commandLine) {
        const command = (commandLine || "").trim()
        if (command.length === 0)
            return

        // The clear-history command must leave the cache truly empty rather
        // than immediately becoming the first new history item.
        if (isDeleteHistoryCommand(command)) {
            writeCommandHistory([])
            return
        }

        let next = (commandHistory || []).slice()
        next.push(command)
        if (next.length > 100)
            next = next.slice(next.length - 100)
        writeCommandHistory(next)
    }

    function replaceBottomInput(text) {
        if (!onBottomInputLine())
            return false

        const r = currentInputRange()
        historyInternalEdit = true
        editor.remove(r.start, r.end)
        editor.insert(r.start, text)
        editor.cursorPosition = r.start + text.length
        historyInternalEdit = false
        editor.forceActiveFocus()
        return true
    }

    function browseCommandHistory(direction) {
        if (!onBottomInputLine() || commandService.busy)
            return false

        const rows = commandHistory || []
        if (rows.length === 0)
            return false

        if (!historyNavigating) {
            const r = currentInputRange()
            historyDraft = editor.text.slice(r.start, r.end)
            historyPrefix = historyDraft.trim()

            let matches = []
            for (let i = 0; i < rows.length; ++i) {
                const candidate = String(rows[i] || "")
                if (historyPrefix.length === 0
                        || candidate.toLowerCase().startsWith(
                            historyPrefix.toLowerCase()))
                    matches.push(candidate)
            }

            if (matches.length === 0)
                return false

            historyMatches = matches
            historyIndex = matches.length
            historyNavigating = true
        }

        if (direction < 0) {
            if (historyIndex > 0) {
                historyIndex -= 1
                replaceBottomInput(historyMatches[historyIndex])
            }
            return true
        }

        if (historyIndex < historyMatches.length - 1) {
            historyIndex += 1
            replaceBottomInput(historyMatches[historyIndex])
        } else {
            historyIndex = historyMatches.length
            replaceBottomInput(historyDraft)
        }
        return true
    }

    function looksLikeCommand(line) {
        return /\/(?:delete(?:\s|$)|weather(?:\/|\s|$)|yt(?:\/|\s|$)|obs\/|calendar\s+add|move\s+|add\s+|reminder\s+|countdown\s+)/i
            .test((line || "").trim())
    }

    function clearPendingCommand() {
        pendingCommandStart = -1
        pendingCommandRaw = ""
    }

    function removeSuccessfulCommand() {
        if (pendingCommandStart < 0 || pendingCommandRaw.length === 0) {
            clearPendingCommand()
            return
        }

        // Only commands that actually returned ok=true enter recall history.
        // Failed commands remain in the notebook and are not cached.
        rememberSuccessfulCommand(pendingCommandRaw)

        const expected = pendingCommandRaw + "\n"
        let start = pendingCommandStart
        let src = editor.text

        // Normally the command is still exactly where Enter placed it. If Qt
        // shifted the range by a character while handling the key event, allow
        // only a tiny local fallback; never search the whole notebook because
        // an identical historical line must not be deleted accidentally.
        if (src.slice(start, start + expected.length) !== expected) {
            const nearby = Math.max(0, start - 2)
            const found = src.indexOf(expected, nearby)
            if (found < 0 || found > start + 2) {
                clearPendingCommand()
                return
            }
            start = found
        }

        const oldCursor = editor.cursorPosition
        const next = src.slice(0, start)
            + src.slice(start + expected.length)

        internalEditorChange = true
        editor.text = next
        internalEditorChange = false

        // FileView writes synchronously, so once a successful result is shown
        // the command is already gone from the one physical notes.txt file.
        notesFile.setText(next)

        editor.cursorPosition = Math.max(
            0,
            Math.min(
                next.length,
                oldCursor > start
                    ? oldCursor - Math.min(expected.length, oldCursor - start)
                    : oldCursor
            )
        )
        editor.forceActiveFocus()
        clearPendingCommand()
    }

    function runCurrentCommand() {
        const pos = Math.max(0, editor.cursorPosition)
        const previousNewline = editor.text.lastIndexOf("\n", Math.max(0, pos - 1))
        const start = previousNewline + 1
        const raw = editor.text.slice(start, pos)
        const line = raw.trim()

        if (!looksLikeCommand(line))
            return false

        if (commandService.busy) {
            showCommandStatus(false, "another Notes command is still running", false)
            return true
        }

        resetHistoryNavigation()
        pendingCommandStart = start
        pendingCommandRaw = raw

        // Move to a clean line while the command runs. On success this exact
        // command line + newline is deleted. On failure it remains for editing.
        editor.insert(pos, "\n")
        commandService.execute(line)
        return true
    }

    function showCommandStatus(ok, message, busy) {
        commandStatusOk = ok
        commandStatusBusy = busy === true
        commandStatus = message || ""
        if (commandStatusBusy)
            commandToastTimer.stop()
        else if (commandStatus.length > 0)
            commandToastTimer.restart()
    }

    NotesCommandService {
        id: commandService

        onStarted: function(commandLine) {
            popup.showCommandStatus(true, "running command…", true)
            popup.commandStarted(commandLine)
        }

        onFinished: function(ok, message) {
            if (ok)
                popup.removeSuccessfulCommand()
            else
                popup.clearPendingCommand()

            popup.showCommandStatus(ok, message, false)
            popup.commandFinished(ok, message)
        }
    }

    Timer {
        id: commandToastTimer
        interval: 10000
        repeat: false
        onTriggered: popup.commandStatus = ""
    }

    FileView {
        id: notesFile
        path: popup.notesPath
        blockLoading: true
        printErrors: true

        onLoaded: {
            if (popup.pendingSession)
                popup.finishNewSession(notesFile.text())
        }

        onLoadFailed: {
            // INSTALL.fish creates the file, but keep a graceful fallback.
            if (popup.pendingSession)
                popup.finishNewSession("")
        }
    }

    FileView {
        id: commandHistoryFile
        path: popup.commandHistoryPath
        blockLoading: true
        printErrors: false
        onLoaded: popup.readCommandHistory()
        onLoadFailed: popup.writeCommandHistory([])
    }

    HyprlandFocusGrab {
        id: keyboardGrab
        windows: [popup]
        active: popup.visible && popup.focusGrabArmed

        // Once Hyprland confirms the grab, move Qt keyboard focus into the
        // editor on the following event-loop turn. This makes both Wayland
        // keyboard focus and QML item focus point at the notes field.
        onActiveChanged: {
            if (active) {
                Qt.callLater(function() {
                    editor.forceActiveFocus()
                })
            }
        }

        onCleared: {
            popup.focusGrabArmed = false
            popup.closeRequested()
        }
    }

    FocusScope {
        id: popupFocus
        anchors.fill: parent
        focus: true
        Keys.onEscapePressed: popup.closeRequested()
    }

    onVisibleChanged: {
        if (visible) {
            // First let the PopupWindow surface actually map. Requesting
            // HyprlandFocusGrab in this same frame is racy on some current
            // Hyprland versions.
            focusGrabArmed = false
            helpOpen = false
            resetHistoryNavigation()
            commandHistoryFile.reload()
            beginNewSession()

            Qt.callLater(function() {
                if (!popup.visible)
                    return

                // Arm the compositor keyboard grab one frame after mapping.
                popup.focusGrabArmed = true

                // Keep a second delayed focus request as a fallback for the
                // short interval before keyboardGrab.active reports true.
                Qt.callLater(function() {
                    if (popup.visible)
                        editor.forceActiveFocus()
                })
            })
        } else {
            focusGrabArmed = false
            pendingSession = false
            resetHistoryNavigation()
        }
    }

    // ---------- Calculator ----------
    function prettyExpression(s) {
        return s.replace(/\*/g, "×").replace(/\//g, "÷")
    }

    function formatNumber(v) {
        if (!Number.isFinite(v))
            return "Error"
        const av = Math.abs(v)
        if ((av !== 0 && av < 0.0000001) || av >= 1000000000000)
            return v.toExponential(8).replace(/\.?0+e/, "e")
        let out = v.toFixed(10)
        out = out.replace(/\.?0+$/, "")
        return out === "-0" ? "0" : out
    }

    function evaluateExpression(source) {
        let s = (source || "").replace(/\s+/g, "")
        let i = 0

        function peek() {
            return i < s.length ? s[i] : ""
        }
        function take() {
            return i < s.length ? s[i++] : ""
        }
        function parseNumber() {
            let start = i
            let sawDot = false
            while (i < s.length) {
                const c = s[i]
                if (c >= "0" && c <= "9") {
                    i++
                } else if (c === "." && !sawDot) {
                    sawDot = true
                    i++
                } else {
                    break
                }
            }
            if (start === i)
                throw new Error("number expected")
            const n = Number(s.slice(start, i))
            if (!Number.isFinite(n))
                throw new Error("bad number")
            return n
        }
        function parseFactor() {
            let sign = 1
            while (peek() === "+" || peek() === "-") {
                if (take() === "-")
                    sign *= -1
            }
            let value
            if (peek() === "(") {
                take()
                value = parseSum()
                if (take() !== ")")
                    throw new Error("missing )")
            } else {
                value = parseNumber()
            }
            return sign * value
        }
        function parseProduct() {
            let value = parseFactor()
            while (peek() === "*" || peek() === "/") {
                const op = take()
                const rhs = parseFactor()
                if (op === "*")
                    value *= rhs
                else {
                    if (rhs === 0)
                        throw new Error("divide by zero")
                    value /= rhs
                }
            }
            return value
        }
        function parseSum() {
            let value = parseProduct()
            while (peek() === "+" || peek() === "-") {
                const op = take()
                const rhs = parseProduct()
                value = op === "+" ? value + rhs : value - rhs
            }
            return value
        }

        if (s.length === 0)
            return 0
        const answer = parseSum()
        if (i !== s.length)
            throw new Error("unexpected input")
        return answer
    }

    function calculate() {
        try {
            const value = evaluateExpression(calcExpression)
            calcResult = formatNumber(value)
            calcExpression = calcResult
            return value
        } catch (e) {
            calcResult = "Error"
            return NaN
        }
    }

    function currentValue() {
        try {
            return evaluateExpression(calcExpression)
        } catch (e) {
            const n = Number(calcResult)
            return Number.isFinite(n) ? n : 0
        }
    }

    function calcAppend(token) {
        if (calcResult === "Error")
            calcResult = "0"
        calcExpression += token
    }

    function calcBackspace() {
        if (calcExpression.length > 0)
            calcExpression = calcExpression.slice(0, -1)
    }

    function calcClear() {
        calcExpression = ""
        calcResult = "0"
    }

    function calcToggleSign() {
        if (calcExpression.length === 0) {
            calcExpression = "-"
        } else if (calcExpression.startsWith("-(") && calcExpression.endsWith(")")) {
            calcExpression = calcExpression.slice(2, -1)
        } else {
            calcExpression = "-(" + calcExpression + ")"
        }
    }

    function calcPercent() {
        const v = currentValue() / 100
        calcResult = formatNumber(v)
        calcExpression = calcResult
    }

    function calcSqrt() {
        const v = currentValue()
        if (v < 0) {
            calcResult = "Error"
            return
        }
        calcResult = formatNumber(Math.sqrt(v))
        calcExpression = calcResult
    }

    function calcSquare() {
        const v = currentValue()
        calcResult = formatNumber(v * v)
        calcExpression = calcResult
    }

    function handleCalc(action) {
        switch (action) {
        case "C": calcClear(); break
        case "BACK": calcBackspace(); break
        case "SIGN": calcToggleSign(); break
        case "PERCENT": calcPercent(); break
        case "SQRT": calcSqrt(); break
        case "SQUARE": calcSquare(); break
        case "EQUALS": calculate(); break
        default: calcAppend(action); break
        }
    }

    function memoryAction(action) {
        const v = currentValue()
        switch (action) {
        case "MC":
            calcMemory = 0
            break
        case "MR":
            calcExpression = formatNumber(calcMemory)
            calcResult = calcExpression
            break
        case "M+":
            calcMemory += v
            break
        case "M-":
            calcMemory -= v
            break
        }
    }

    // Gradient card border matching the existing ML4W popup language.
    Rectangle {
        anchors.fill: parent
        radius: 12
        gradient: Gradient {
            orientation: Gradient.Vertical
            GradientStop { position: 0.0; color: Theme.primary }
            GradientStop { position: 1.0; color: Theme.on_primary }
        }

        Rectangle {
            anchors.fill: parent
            anchors.margins: 2
            radius: parent.radius - anchors.margins
            color: Theme.background
        }
    }

    RowLayout {
        anchors.fill: parent
        anchors.margins: 14
        spacing: 12

        // ==========================
        // CALCULATOR — LEFT
        // ==========================
        Rectangle {
            Layout.preferredWidth: 248
            Layout.fillHeight: true
            radius: 10
            color: Qt.rgba(
                Theme.on_background.r,
                Theme.on_background.g,
                Theme.on_background.b,
                0.055
            )
            border.color: Qt.rgba(
                Theme.primary.r,
                Theme.primary.g,
                Theme.primary.b,
                0.30
            )
            border.width: 1

            ColumnLayout {
                anchors.fill: parent
                anchors.margins: 10
                spacing: 7

                Text {
                    Layout.fillWidth: true
                    text: "CALCULATOR"
                    color: Theme.primary
                    font.family: Theme.fontFamily
                    font.pixelSize: 11
                    font.bold: true
                }

                Rectangle {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 74
                    radius: 8
                    color: Qt.rgba(
                        Theme.on_background.r,
                        Theme.on_background.g,
                        Theme.on_background.b,
                        0.045
                    )

                    Column {
                        anchors.fill: parent
                        anchors.margins: 9
                        spacing: 4

                        Text {
                            width: parent.width
                            height: 23
                            text: popup.prettyExpression(popup.calcExpression)
                            horizontalAlignment: Text.AlignRight
                            verticalAlignment: Text.AlignVCenter
                            elide: Text.ElideLeft
                            color: Qt.rgba(
                                Theme.on_background.r,
                                Theme.on_background.g,
                                Theme.on_background.b,
                                0.70
                            )
                            font.family: Theme.fontFamily
                            font.pixelSize: 12
                        }

                        Text {
                            width: parent.width
                            height: 31
                            text: popup.calcResult
                            horizontalAlignment: Text.AlignRight
                            verticalAlignment: Text.AlignVCenter
                            elide: Text.ElideLeft
                            color: Theme.on_background
                            font.family: Theme.fontFamily
                            font.pixelSize: 23
                            font.bold: true
                        }
                    }
                }

                RowLayout {
                    Layout.fillWidth: true
                    spacing: 5

                    Repeater {
                        model: ["MC", "MR", "M+", "M-"]
                        delegate: Rectangle {
                            required property var modelData
                            Layout.fillWidth: true
                            implicitHeight: 30
                            radius: 6
                            color: memMouse.containsMouse
                                ? Qt.rgba(Theme.primary.r, Theme.primary.g, Theme.primary.b, 0.18)
                                : "transparent"

                            Text {
                                anchors.centerIn: parent
                                text: modelData
                                color: Theme.primary
                                font.family: Theme.fontFamily
                                font.pixelSize: 11
                                font.bold: true
                            }

                            MouseArea {
                                id: memMouse
                                anchors.fill: parent
                                hoverEnabled: true
                                cursorShape: Qt.PointingHandCursor
                                onClicked: popup.memoryAction(modelData)
                            }
                        }
                    }
                }

                GridLayout {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    columns: 4
                    columnSpacing: 5
                    rowSpacing: 5

                    Repeater {
                        model: [
                            { "label": "C",  "action": "C" },
                            { "label": "⌫",  "action": "BACK" },
                            { "label": "(",  "action": "(" },
                            { "label": ")",  "action": ")" },

                            { "label": "7",  "action": "7" },
                            { "label": "8",  "action": "8" },
                            { "label": "9",  "action": "9" },
                            { "label": "÷",  "action": "/" },

                            { "label": "4",  "action": "4" },
                            { "label": "5",  "action": "5" },
                            { "label": "6",  "action": "6" },
                            { "label": "×",  "action": "*" },

                            { "label": "1",  "action": "1" },
                            { "label": "2",  "action": "2" },
                            { "label": "3",  "action": "3" },
                            { "label": "−",  "action": "-" },

                            { "label": "±",  "action": "SIGN" },
                            { "label": "0",  "action": "0" },
                            { "label": ".",  "action": "." },
                            { "label": "+",  "action": "+" },

                            { "label": "%",  "action": "PERCENT" },
                            { "label": "√",  "action": "SQRT" },
                            { "label": "x²", "action": "SQUARE" },
                            { "label": "=",  "action": "EQUALS" }
                        ]

                        delegate: Rectangle {
                            required property var modelData
                            Layout.fillWidth: true
                            Layout.fillHeight: true
                            Layout.minimumHeight: 38
                            radius: 7

                            readonly property bool equalsButton:
                                modelData.action === "EQUALS"
                            readonly property bool operatorButton:
                                modelData.action === "+"
                                || modelData.action === "-"
                                || modelData.action === "*"
                                || modelData.action === "/"
                                || modelData.action === "SQRT"
                                || modelData.action === "SQUARE"
                                || modelData.action === "PERCENT"

                            color: equalsButton
                                ? Theme.primary
                                : (keyMouse.containsMouse
                                    ? Qt.rgba(Theme.primary.r, Theme.primary.g, Theme.primary.b, 0.18)
                                    : Qt.rgba(
                                        Theme.on_background.r,
                                        Theme.on_background.g,
                                        Theme.on_background.b,
                                        0.040
                                      ))

                            border.width: equalsButton ? 0 : 1
                            border.color: operatorButton
                                ? Qt.rgba(Theme.primary.r, Theme.primary.g, Theme.primary.b, 0.35)
                                : Qt.rgba(
                                    Theme.on_background.r,
                                    Theme.on_background.g,
                                    Theme.on_background.b,
                                    0.08
                                  )

                            Text {
                                anchors.centerIn: parent
                                text: modelData.label
                                color: parent.equalsButton
                                    ? Theme.background
                                    : (parent.operatorButton ? Theme.primary : Theme.on_background)
                                font.family: Theme.fontFamily
                                font.pixelSize: 15
                                font.bold: parent.operatorButton || parent.equalsButton
                            }

                            MouseArea {
                                id: keyMouse
                                anchors.fill: parent
                                hoverEnabled: true
                                cursorShape: Qt.PointingHandCursor
                                onClicked: popup.handleCalc(modelData.action)
                            }
                        }
                    }
                }
            }
        }

        // ==========================
        // ONE GIANT NOTES FILE — RIGHT
        // ==========================
        Rectangle {
            Layout.fillWidth: true
            Layout.fillHeight: true
            radius: 10
            color: Qt.rgba(
                Theme.on_background.r,
                Theme.on_background.g,
                Theme.on_background.b,
                0.032
            )
            border.width: 1
            border.color: Qt.rgba(
                Theme.primary.r,
                Theme.primary.g,
                Theme.primary.b,
                0.20
            )
            clip: true

            Flickable {
                id: notesFlick
                anchors.fill: parent
                anchors.margins: 4
                clip: true
                boundsBehavior: Flickable.StopAtBounds
                contentWidth: width
                contentHeight: editor.height

                ScrollBar.vertical: ScrollBar {
                    policy: ScrollBar.AsNeeded
                }

                TextEdit {
                    id: editor
                    width: Math.max(1, notesFlick.width - 12)
                    // One whole visual page below the physical file contents.
                    // This space exists only in the UI and is never saved.
                    height: Math.max(
                        notesFlick.height,
                        contentHeight + notesFlick.height
                    )
                    leftPadding: 14
                    rightPadding: 44
                    topPadding: 14
                    bottomPadding: 14

                    enabled: !popup.helpOpen
                    textFormat: TextEdit.PlainText
                    wrapMode: TextEdit.Wrap
                    selectByMouse: true
                    persistentSelection: true

                    color: Theme.on_background
                    selectionColor: Theme.primary
                    selectedTextColor: Theme.background
                    font.family: Theme.fontFamily
                    font.pixelSize: 14

                    Keys.onPressed: function(event) {
                        const enter = event.key === Qt.Key_Return
                            || event.key === Qt.Key_Enter
                        const shift = (event.modifiers & Qt.ShiftModifier) !== 0
                        const plain = event.modifiers === Qt.NoModifier

                        if (enter && !shift && popup.runCurrentCommand()) {
                            event.accepted = true
                            return
                        }

                        if (plain && (event.key === Qt.Key_Up
                                || event.key === Qt.Key_PageUp)
                                && popup.browseCommandHistory(-1)) {
                            event.accepted = true
                            return
                        }

                        if (plain && (event.key === Qt.Key_Down
                                || event.key === Qt.Key_PageDown)
                                && popup.browseCommandHistory(1)) {
                            event.accepted = true
                        }
                    }

                    onTextChanged: {
                        // A real user edit leaves history-browsing mode. Edits
                        // performed by history recall itself keep the browse
                        // cursor alive for repeated Up/Down presses.
                        if (!popup.historyInternalEdit
                                && !popup.internalEditorChange)
                            popup.resetHistoryNavigation()

                        // Synchronous FileView write: every character is persisted.
                        if (!popup.internalEditorChange)
                            notesFile.setText(editor.text)
                    }
                }
            }

            // Command reference. This is deliberately a tiny overlay rather
            // than a second popup so keyboard focus stays inside Notes.
            Rectangle {
                id: helpButton
                z: 40
                anchors.top: parent.top
                anchors.right: parent.right
                anchors.topMargin: 8
                anchors.rightMargin: 8
                width: 26
                height: 26
                radius: 13
                color: helpMouse.containsMouse || popup.helpOpen
                    ? Theme.primary
                    : Qt.rgba(
                        Theme.on_background.r,
                        Theme.on_background.g,
                        Theme.on_background.b,
                        0.08
                      )
                border.width: popup.helpOpen ? 0 : 1
                border.color: Qt.rgba(
                    Theme.primary.r, Theme.primary.g, Theme.primary.b, 0.30)

                Text {
                    anchors.centerIn: parent
                    text: "?"
                    color: helpMouse.containsMouse || popup.helpOpen
                        ? Theme.background : Theme.primary
                    font.family: Theme.fontFamily
                    font.pixelSize: 14
                    font.bold: true
                }

                MouseArea {
                    id: helpMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    cursorShape: Qt.PointingHandCursor
                    onClicked: {
                        popup.helpOpen = !popup.helpOpen
                        if (!popup.helpOpen)
                            editor.forceActiveFocus()
                    }
                }
            }

            Rectangle {
                z: 30
                anchors.fill: parent
                visible: popup.helpOpen
                radius: 9
                color: Theme.background
                border.width: 1
                border.color: Qt.rgba(
                    Theme.primary.r, Theme.primary.g, Theme.primary.b, 0.28)

                Flickable {
                    id: helpFlick
                    anchors.fill: parent
                    anchors.margins: 12
                    anchors.topMargin: 42
                    clip: true
                    contentWidth: width
                    contentHeight: helpText.paintedHeight + 12
                    boundsBehavior: Flickable.StopAtBounds

                    ScrollBar.vertical: ScrollBar {
                        policy: ScrollBar.AsNeeded
                    }

                    Text {
                        id: helpText
                        width: Math.max(1, helpFlick.width - 12)
                        wrapMode: Text.Wrap
                        textFormat: Text.PlainText
                        color: Theme.on_background
                        font.family: Theme.fontFamily
                        font.pixelSize: 12
                        lineHeight: 1.22
                        text:
                            "COMMANDS  ·  Enter runs · ↑/PageUp history · ↓/PageDown forward · max 100\n"
                          + "success disappears · failure stays · Shift+Enter = newline\n\n"
                          + "COUNTDOWN / REMINDERS\n"
                          + "(hello)/countdown 10h\n"
                          + "HELLO/reminder 1h\n"
                          + "()/delete   clear all active countdowns + scheduled reminders\n"
                          + "()/delete cash   clear command recall history\n"
                          + "()/delete cache  alias for the same history clear\n\n"
                          + "WEATHER\n"
                          + "()/weather update now   force fresh forecast immediately\n\n"
                          + "CALENDAR — CREATE\n"
                          + "Dentist/add personal day 30.08.2026\n"
                          + "Meeting/add personal time 8:30 - 13:30 12.09.2027\n"
                          + "Meeting/add personal time 8:30 - 13:30 12.09.2027 / reminder 1h\n"
                          + "Dentist/add personal day 30.08.2026 / reminder 2h\n\n"
                          + "CALENDAR — EXISTING EVENT\n"
                          + "HELLO/calendar add countdown\n"
                          + "HELLO/calendar add countdown / reminder 1h\n"
                          + "HELLO/calendar add2 countdown / reminder 1h\n"
                          + "HELLO/calendar add3 countdown / reminder 30m\n"
                          + "add = next match · add2 = second · add3 = third\n\n"
                          + "CALENDAR — MOVE / DELETE\n"
                          + "Meeting/move personal time 8:30 15:00 01.01.2029\n"
                          + "Holiday/move personal day 01.01.2029\n"
                          + "Meeting/delete personal next\n"
                          + "Meeting/delete personal all\n"
                          + "Meeting/delete personal next 01.01.2029\n"
                          + "Meeting/delete personal all 01.01.2029\n"
                          + "move = next future match in that calendar; keeps event properties + reminders\n"
                          + "next = one match · all = every matching event; optional date filters that day\n\n"
                          + "YOUTUBE MUSIC / PEAR\n"
                          + "Daft Punk/yt/search play 1\n"
                          + "Gym/yt/playlist/play shuffle\n"
                          + "Gym/yt/playlist/play 1\n"
                          + "Gym/yt/playlist/play 5\n"
                          + "Gym/yt/play shuffle\n"
                          + "/yt/play shuffle\n"
                          + "/yt   (or ()/yt)\n"
                          + "/yt/last/random   (or ()/yt/last/random)\n"
                          + "/yt/last/1   (or ()/yt/last/1)\n"
                          + "/yt/last/2   (or ()/yt/last/2)\n\n"
                          + "OBSIDIAN · content-action[/timestamp]\n"
                          + "NAME/obs/push all-new\n"
                          + "NAME/obs/push all-new/timestamp\n"
                          + "NAME/obs/push all-merge\n"
                          + "NAME/obs/push all-merge/timestamp\n"
                          + "NAME/obs/push last-new\n"
                          + "NAME/obs/push last-new/timestamp\n"
                          + "NAME/obs/push last-merge\n"
                          + "NAME/obs/push last-merge/timestamp\n"
                          + "new: new graph node; /timestamp changes filename\n"
                          + "merge: existing NAME.md; /timestamp adds time header\n\n"
+ "Successful command lines are removed from notes.txt immediately "
                          + "and kept in a separate 100-entry recall cache. Failed commands stay "
                          + "so you can edit and retry them. Up/PageUp searches backward; "
                          + "Down/PageDown moves forward. "
                          + "The Notes bar slot shows command results for 10 seconds. "
                          + "Afterward it returns to the earliest active reminder/countdown, "
                          + "or the normal Notes icon. YouTube Music playback itself is shown "
                          + "only by the dedicated YTMusic widget."
                    }
                }
            }
        }
    }

    // Transient command result. Successful command cleanup is handled above.
    Rectangle {
        id: commandToast
        z: 50
        visible: popup.commandStatus.length > 0
        anchors.right: parent.right
        anchors.bottom: parent.bottom
        anchors.rightMargin: 24
        anchors.bottomMargin: 22
        width: Math.min(420, Math.max(180, commandToastText.implicitWidth + 28))
        height: 34
        radius: 8
        color: Qt.rgba(
            Theme.primary.r,
            Theme.primary.g,
            Theme.primary.b,
            popup.commandStatusOk ? 0.18 : 0.10
        )
        border.width: 1
        border.color: popup.commandStatusOk
            ? Qt.rgba(Theme.primary.r, Theme.primary.g, Theme.primary.b, 0.55)
            : Qt.rgba(Theme.on_background.r, Theme.on_background.g, Theme.on_background.b, 0.40)

        Text {
            id: commandToastText
            anchors.fill: parent
            anchors.leftMargin: 10
            anchors.rightMargin: 10
            verticalAlignment: Text.AlignVCenter
            text: (popup.commandStatusBusy
                    ? "↻  "
                    : (popup.commandStatusOk ? "✓  " : "!  "))
                + popup.commandStatus
            color: popup.commandStatusOk ? Theme.primary : Theme.on_background
            font.family: Theme.fontFamily
            font.pixelSize: 12
            font.bold: true
            elide: Text.ElideRight
        }
    }
}
