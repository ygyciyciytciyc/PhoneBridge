import Quickshell
import Quickshell.Io
import QtQuick

Scope {
    id: root

    readonly property string backendPath:
        Quickshell.shellPath("StatusbarApp/notes/NotesCommandBackend.py")

    property bool busy: false
    property string lastError: ""

    signal started(string commandLine)
    signal finished(bool ok, string message)

    function execute(commandLine) {
        const line = (commandLine || "").trim()
        if (line.length === 0)
            return
        if (commandProc.running) {
            root.finished(false, "another Notes command is still running")
            return
        }

        root.lastError = ""
        root.busy = true
        root.started(line)
        commandProc.command = [
            "python3",
            root.backendPath,
            "--command",
            line
        ]
        commandProc.running = true
    }

    Process {
        id: commandProc

        stdout: StdioCollector {
            onStreamFinished: {
                const raw = this.text.trim()
                if (raw.length === 0) {
                    root.finished(false,
                        root.lastError.length > 0
                            ? root.lastError
                            : "Notes command backend returned no result")
                    return
                }

                try {
                    const payload = JSON.parse(raw.split("\n").pop())
                    root.finished(
                        payload.ok === true,
                        payload.message || (payload.ok ? "command completed" : "command failed")
                    )
                } catch (e) {
                    root.finished(false, "could not read command result: " + e)
                }
            }
        }

        stderr: StdioCollector {
            onStreamFinished: {
                const msg = this.text.trim()
                if (msg.length > 0) {
                    root.lastError = msg
                    console.warn("notes command backend:", msg)
                }
            }
        }

        onRunningChanged: {
            if (!running)
                root.busy = false
        }
    }
}
