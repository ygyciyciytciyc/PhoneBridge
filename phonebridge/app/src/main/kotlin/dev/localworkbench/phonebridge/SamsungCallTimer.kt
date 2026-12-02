package dev.localworkbench.phonebridge

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

private val elapsedFormat = Regex("""(?:\d{1,2}:)?\d{1,2}:[0-5]\d""")

internal fun callTimerSeconds(label: CharSequence?): Long? {
    val time = label?.toString()?.trim() ?: return null
    if (!elapsedFormat.matches(time)) return null
    val parts = time.split(':').map(String::toLong)
    if (parts.size == 3 && parts[1] >= 60) return null
    return parts.fold(0L) { total, part -> total * 60 + part }
}

internal class AdvancingCallTimer {
    private var callId: String? = null
    private var previousSeconds = 0L
    private var sampledAt = 0L

    fun reset() { callId = null }

    fun confirmed(call: CallSession, seconds: Long, now: Long, elapsedNow: Long): Long? {
        val age = now - call.createdAt
        if (age < 0 || seconds < 0 || seconds > age / 1000 + 1) {
            reset()
            return null
        }
        val tick = seconds - previousSeconds
        val interval = elapsedNow - sampledAt
        val advancing = call.id == callId && interval in 0..4000 && tick in 1..(interval / 1000 + 1)
        if (callId != call.id || seconds != previousSeconds || interval > 4000) {
            callId = call.id
            previousSeconds = seconds
            sampledAt = elapsedNow
        }
        return if (advancing) (now - seconds * 1000).coerceIn(call.createdAt, now) else null
    }
}

/** Watches only the visible timer in Samsung's call UI during setup of one outgoing call. */
internal class SamsungCallTimer(private val app: Bridge, private val window: () -> AccessibilityNodeInfo?) {
    companion object { const val PACKAGE = "com.samsung.android.incallui" }

    private val handler = Handler(Looper.getMainLooper())
    private val clock = AdvancingCallTimer()
    private val sample = Runnable { sampleVisibleCall() }
    private val timerIds = listOf("call_time", "display_call_time", "chronometer")
    private var windowId = -1

    private fun pending(): CallSession? {
        if (app.localDialer.selected || !app.link.authenticated || !app.prefs.value.calls || !app.prefs.value.accessibility) return null
        val call = app.calls.live.value.values.filter { it.provider == "cellular" }.singleOrNull() ?: return null
        return call.takeIf { it.direction == "outgoing" && it.state in setOf(Phase.DIALING, Phase.CONNECTING)
            && it.id !in app.telecom && !app.calls.protected(it.id) }
    }

    fun changed() {
        if (pending() == null) stop()
        else if (!handler.hasCallbacks(sample)) handler.post(sample)
    }

    fun stop() { handler.removeCallbacks(sample); clock.reset(); windowId = -1 }

    private fun sampleVisibleCall() {
        val call = pending() ?: return stop()
        val root = window()
        if (root?.packageName?.toString() != PACKAGE) return stop()
        if (windowId != root.windowId) { clock.reset(); windowId = root.windowId }
        val now = System.currentTimeMillis()
        fun durations(nodes: List<AccessibilityNodeInfo>) = nodes.asSequence()
            .filter { it.isVisibleToUser && it.packageName?.toString() == PACKAGE }
            .mapNotNull { callTimerSeconds(it.text) ?: callTimerSeconds(it.contentDescription) }
            .filter { it <= (now - call.createdAt) / 1000 + 1 }.distinct().toList()
        val named = timerIds.flatMap { root.findAccessibilityNodeInfosByViewId("$PACKAGE:id/$it") }
        val times = durations(named).ifEmpty {
            // Some Samsung layouts expose an elapsed TextView without a public resource ID.
            durations(root.findAccessibilityNodeInfosByText(":").filter {
                it.className == "android.widget.Chronometer" || it.className == "android.widget.TextView"
            })
        }
        val seconds = times.singleOrNull()
        if (seconds == null) clock.reset()
        else {
            val connected = clock.confirmed(call, seconds, now, SystemClock.elapsedRealtime())
            if (connected != null) {
                app.calls.publish(call.copy(state = Phase.ACTIVE, connectedAt = connected))
                return stop()
            }
        }
        if (now - call.createdAt in 0..120_000) handler.postDelayed(sample, 750)
    }
}
