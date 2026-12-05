package dev.localworkbench.phone

import androidx.core.net.toUri

import androidx.core.content.edit

import android.app.*
import android.content.*
import android.hardware.*
import android.service.notification.Condition
import android.service.notification.ZenPolicy
import android.telecom.*

class CallQuiet(private val app: PhoneApp) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val uri = "condition://dev.localworkbench.phone/in-call".toUri()
    private val prefs get() = app.book.prefs
    private var last: Boolean? = null

    fun update(active: Boolean) {
        val wanted = active && prefs.getBoolean("callDnd", false)
        if (!manager.isNotificationPolicyAccessGranted || last == wanted) return
        runCatching {
            var id = prefs.getString("callRule", null)?.takeIf { manager.getAutomaticZenRule(it)?.conditionId == uri }
            if (id == null && wanted) {
                val policy = ZenPolicy.Builder().allowCalls(ZenPolicy.PEOPLE_TYPE_ANYONE)
                    .allowMessages(ZenPolicy.PEOPLE_TYPE_NONE).allowConversations(ZenPolicy.CONVERSATION_SENDERS_NONE)
                    .allowAlarms(true).allowRepeatCallers(true).showPeeking(false).build()
                id = manager.addAutomaticZenRule(AutomaticZenRule.Builder("Quiet notifications during calls", uri)
                    .setType(AutomaticZenRule.TYPE_OTHER).setZenPolicy(policy)
                    .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY).build())
                prefs.edit { putString("callRule", id) }
            }
            if (id != null) manager.setAutomaticZenRuleState(id, Condition(uri, if (wanted) "Call in progress" else "Call finished",
                if (wanted) Condition.STATE_TRUE else Condition.STATE_FALSE))
            last = wanted
        }
    }
}

class FoldControls(private val app: PhoneApp) : SensorEventListener {
    private val manager = app.getSystemService(SensorManager::class.java)
    private var position: Boolean? = null
    private var listening = false
    fun watch(active: Boolean) {
        if (active == listening) return
        if (active) {
            val hinge = manager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) ?: return
            listening = manager.registerListener(this, hinge, SensorManager.SENSOR_DELAY_NORMAL)
        } else {
            manager.unregisterListener(this)
            position = null
            listening = false
        }
    }
    override fun onSensorChanged(event: SensorEvent) {
        val opened = when (event.values.firstOrNull() ?: return) {
            in 0f..12f -> false
            in 150f..360f -> true
            else -> return
        }
        val previous = position
        position = opened
        if (previous == null || opened == previous) return
        val e = app.calls.entries.singleOrNull() ?: return
        if (e.emergency(app)) return
        val p = app.book.prefs
        if (!opened && p.getBoolean("foldEnd", false) && e.state == Call.STATE_ACTIVE) { e.call.disconnect(); return }
        if (opened && p.getBoolean("foldAnswer", false) && e.incoming) e.call.answer(VideoProfile.STATE_AUDIO_ONLY)
        val route = when {
            opened && p.getBoolean("foldEar", false) -> CallEndpoint.TYPE_EARPIECE
            !opened && p.getBoolean("foldSpeaker", false) -> CallEndpoint.TYPE_SPEAKER
            else -> return
        }
        app.calls.endpoints.firstOrNull { it.endpointType == route }?.let { app.calls.route(it) }
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    companion object {
        fun supported(context: Context) = context.getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) != null
    }
}
