import QtQuick
import QtCore
import Quickshell
import Quickshell.Io
import "GreetingPresets.js" as Presets

Scope {
    id: library
    required property PhoneBook book
    readonly property var initial: ({greetings: Presets.greetings, globalId: "generic", assignments: {}, seconds: 60, beep: true})
    property var prefs: initial
    readonly property var greetings: prefs.greetings
    property int token: 0
    property bool busy: false
    property bool recording: false
    property string error: ""
    property bool ready: false
    property var queue: []
    signal prepared(string asset, real duration)
    Settings {
        id: disk
        location: StandardPaths.writableLocation(StandardPaths.GenericDataLocation) + "/quickshell/phone-voicemail.ini"
    }
    Component.onCompleted: {
        try {
            const saved = JSON.parse(disk.value("preferences","null"))
            if (saved && Array.isArray(saved.greetings)) prefs = Object.assign({}, initial, saved)
        } catch (e) { error = "Could not read the saved voicemail preferences." }
    }
    function write(changes) {
        const updated = Object.assign({}, prefs, changes)
        disk.setValue("preferences", JSON.stringify(updated))
        disk.sync()
        prefs = updated
    }
    function lookup(id) { return greetings.find(g => g.id === id) || null }
    function fallback() { return lookup(prefs.globalId) || lookup("generic") || Presets.greetings[0] }
    function forNumber(number) {
        return book.dialable(number) && lookup(prefs.assignments[book.key(number)]) || fallback()
    }
    function beepFor(greeting) { return greeting.beep === "inherit" ? prefs.beep : greeting.beep === "on" }
    function playback(greeting) { return Object.assign({}, greeting, {beep:beepFor(greeting)}) }
    function assign(number, id) {
        if (!book.dialable(number) || (id && !lookup(id))) return false
        const assignments = Object.assign({}, prefs.assignments)
        if (id) assignments[book.key(number)] = id
        else delete assignments[book.key(number)]
        write({assignments: assignments})
        return true
    }
    function setGlobal(id) { if (lookup(id)) write({globalId:id}) }
    function setSeconds(seconds) {
        if (Number.isInteger(seconds) && seconds >= 1 && seconds <= 600) write({seconds:seconds})
    }
    function put(id, values) {
        const previous = lookup(id)
        if (id && (!previous || id === "generic") || !values.name.trim() || !values.asset) return false
        const entry = Object.assign({}, values, {id: id || book.makeId(), name: values.name.trim()})
        write({greetings: previous ? greetings.map(g => g.id === id ? entry : g) : greetings.concat([entry])})
        if (previous && previous.asset !== entry.asset) discard(previous.asset)
        return true
    }
    function remove(id) {
        const old = lookup(id)
        if (!old || id === "generic") return
        const assignments = Object.assign({}, prefs.assignments)
        for (const number of Object.keys(assignments)) {
            if (assignments[number] === id) delete assignments[number]
        }
        write({greetings:greetings.filter(g => g.id !== id), assignments:assignments,
               globalId:prefs.globalId === id ? "generic" : prefs.globalId})
        discard(old.asset)
    }
    function discard(asset) {
        if (/^[a-f0-9]{32}$/.test(asset) && !greetings.some(g => g.asset === asset))
            send({op:"discard",asset:asset})
    }
    function send(cmd) {
        const line = JSON.stringify(cmd) + "\n"
        if (ready) worker.write(line)
        else { queue = queue.concat([line]); if (!worker.running) worker.running = true }
    }
    function prepare(source, input) {
        cancel()
        busy = true; error = ""
        send({op:"prepare", token:token, source:source, text:input, path:input, seconds:prefs.seconds})
    }
    function finishRecording() { if (busy) send({op:"stop", token:token}) }
    function cancel() {
        if (busy) send({op:"cancel", token:token})
        token++; busy = false; recording = false; error = ""
    }
    Process {
        id: worker
        command: ["python3","-B",Quickshell.shellPath("CallApp/voicemail_media.py")]
        stdinEnabled: true
        onStarted: { library.ready = true; for (const line of library.queue) write(line); library.queue = [] }
        onExited: (code, status) => {
            library.ready = false
            if (library.busy) library.error = "Greeting audio stopped. Please try again."
            library.busy = false; library.recording = false
        }
        stdout: SplitParser {
            onRead: line => {
                let info
                try { info = JSON.parse(line) } catch (e) { return }
                if (info.token !== library.token) {
                    if (info.event === "asset") library.discard(info.asset)
                    return
                }
                if (info.event === "recording") { library.recording = true; return }
                library.recording = false; library.busy = false
                if (info.event === "asset") library.prepared(info.asset, info.duration)
                else if (info.event === "error") library.error = info.text
            }
        }
    }
}
