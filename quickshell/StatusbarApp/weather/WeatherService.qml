import Quickshell
import Quickshell.Io
import QtQuick

Scope {
    id: root

    property string backendPath: Quickshell.shellPath("StatusbarApp/weather/WeatherBackend.py")
    readonly property string xdgCacheHome:
        Quickshell.env("XDG_CACHE_HOME")
            || (Quickshell.env("HOME") + "/.cache")
    readonly property string reloadSignalPath:
        xdgCacheHome + "/ml4w-weather/reload.request.json"
    property var data: ({})
    property bool ready: false
    property bool loading: false
    property string error: ""

    // Forecast JSON is rebuilt every five minutes during normal operation.
    property int refreshMinutes: 5
    property int retrySeconds: 30

    // The old v3 service used only a QtQuick Timer. QtQuick timers are tied to
    // the animation timer, so a session lock / DPMS / sleep can leave the
    // widget displaying the pre-lock snapshot until that timer gets another
    // useful tick. SystemClock watches real wall time instead.
    property double lastClockMs: 0
    property double lastRequestMs: 0
    property double lastSuccessMs: 0

    // File-backed command bridge. This deliberately replaces nested qs IPC.
    property string lastReloadSignal: ""
    property bool pendingSignalReload: false

    function consumeReloadSignal(text) {
        const token = (text || "").trim()
        if (token.length === 0)
            return

        // Consume even the first observed token. This avoids a race where a
        // command is issued immediately after Quickshell starts, before the
        // service has established a baseline from the request file.
        if (token === root.lastReloadSignal)
            return

        root.lastReloadSignal = token
        if (weatherProc.running) {
            root.pendingSignalReload = true
            return
        }

        // Notes already force-fetched the network data. A normal refresh here
        // therefore reads the new five-minute cache without a second API call.
        root.refresh(false)
    }

    function generatedMs(): double {
        const stamp = root.data?.generated ?? ""
        if (!stamp)
            return 0
        const ms = Date.parse(stamp)
        return Number.isFinite(ms) ? ms : 0
    }

    function dataAgeMs(nowMs): double {
        const generated = root.generatedMs()
        if (generated <= 0)
            return Number.POSITIVE_INFINITY
        return Math.max(0, nowMs - generated)
    }

    function refresh(force) {
        if (weatherProc.running)
            return

        root.loading = true
        root.error = ""
        root.lastRequestMs = Date.now()

        weatherProc.command = force
            ? ["python3", root.backendPath, "--force"]
            : ["python3", root.backendPath]
        weatherProc.running = true
    }

    // Called from the bar/popup when the user interacts with it. If the data
    // is older than the configured refresh period, bypass the five-minute
    // Python cache immediately.
    function ensureFresh(forceIfStale) {
        const nowMs = Date.now()
        const stale = !root.ready
            || root.dataAgeMs(nowMs) >= root.refreshMinutes * 60 * 1000
        if (stale)
            root.refresh(forceIfStale !== false)
    }

    function accept(text) {
        try {
            const parsed = JSON.parse(text)

            // If a wake-up refresh races the network coming back, keep the
            // previous forecast visible and retry on the next clock check.
            // Do not turn a perfectly usable old snapshot into --° / --%.
            if (parsed.error && !parsed.current) {
                root.error = parsed.error
                if (!root.data?.current)
                    root.ready = false
                return
            }

            root.data = parsed
            root.error = parsed.error ?? ""
            root.ready = parsed.current !== undefined
            if (root.ready)
                root.lastSuccessMs = Date.now()
        } catch (e) {
            root.error = "Weather JSON: " + e
            if (!root.data?.current)
                root.ready = false
        }
    }

    // This is the important v4 behavior. SystemClock is based on the actual
    // system clock instead of the QtQuick animation timer. On the first minute
    // after an unlock/wake, the wall-clock gap is visible here immediately.
    function clockTick(nowDate) {
        const nowMs = nowDate.getTime()
        if (!Number.isFinite(nowMs))
            return

        if (root.lastClockMs <= 0) {
            root.lastClockMs = nowMs
            root.ensureFresh(false)
            return
        }

        const gapMs = Math.max(0, nowMs - root.lastClockMs)
        root.lastClockMs = nowMs

        // A missed run of several seconds means lock/DPMS/suspend/clock jump.
        // SystemClock.Seconds normally moves in ~1 s steps, so after waking this
        // becomes a large wall-time gap on the very first clock update.
        const wokeOrJumped = gapMs > 5 * 1000
        const forecastStale = !root.ready
            || root.dataAgeMs(nowMs) >= root.refreshMinutes * 60 * 1000
        const retryAllowed = root.lastRequestMs <= 0
            || nowMs - root.lastRequestMs >= root.retrySeconds * 1000

        if ((wokeOrJumped || forecastStale) && retryAllowed)
            root.refresh(true)
    }

    Process {
        id: weatherProc

        stdout: StdioCollector {
            onStreamFinished: root.accept(this.text)
        }

        stderr: StdioCollector {
            onStreamFinished: {
                const msg = this.text.trim()
                if (msg.length > 0)
                    console.warn("weather backend:", msg)
            }
        }

        onRunningChanged: {
            if (!running) {
                root.loading = false
                if (root.pendingSignalReload) {
                    root.pendingSignalReload = false
                    Qt.callLater(function() { root.refresh(false) })
                }
            }
        }
    }

    // Quickshell-native wall-clock source. Seconds precision lets wake/unlock
    // detection happen on the first clock update instead of waiting for a QML
    // animation timer. It does no network work unless data is stale or a real
    // wall-clock jump is detected.
    FileView {
        id: reloadSignalFile
        path: root.reloadSignalPath
        blockLoading: true
        printErrors: false
        onLoaded: root.consumeReloadSignal(reloadSignalFile.text())
    }

    SystemClock {
        id: wallClock
        precision: SystemClock.Seconds
        onDateChanged: {
            root.clockTick(date)
            // One tiny local-file reload per second; no network activity.
            reloadSignalFile.reload()
        }
    }

    Component.onCompleted: {
        root.lastClockMs = Date.now()
        reloadSignalFile.reload()
        root.refresh(false)
    }
}
