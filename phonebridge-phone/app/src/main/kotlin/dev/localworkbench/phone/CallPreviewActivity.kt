package dev.localworkbench.phone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.telecom.Call
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.delay

/** Settings preview. Sample callers and controls live entirely in this activity. */
class CallPreviewActivity : ComponentActivity() {
    companion object {
        fun intent(context: Context, incoming: Boolean) = Intent(context, CallPreviewActivity::class.java)
            .putExtra("incoming", incoming)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = (application as PhoneApp).book.prefs
        setContent {
            PhoneTheme {
                val style = rememberPhoneStyle(prefs, calls = true)
                var phase by rememberSaveable { mutableIntStateOf(if (intent.getBooleanExtra("incoming", true)) Call.STATE_RINGING else Call.STATE_ACTIVE) }
                var muted by rememberSaveable { mutableStateOf(false) }
                var seconds by rememberSaveable { mutableLongStateOf(if (phase == Call.STATE_ACTIVE) 42 else 0) }
                var tray by rememberSaveable { mutableStateOf("") }
                var route by rememberSaveable { mutableStateOf("Handset") }
                var message by remember { mutableStateOf("") }
                LaunchedEffect(phase) { while (phase == Call.STATE_ACTIVE) { delay(1000); seconds++ } }
                PhoneStyleSurface(this, style, showBackdrop = true,
                    unavailable = { message = "Background unavailable. Choose another file in Call screen style." }) {
                    CallFace(CallFaceState("Avery Quinn", "+1 202 555 0183", phase, seconds = seconds,
                        muted = muted, canHold = true, canReply = true, compact = prefs.getString("callLayout", "Portrait") == "Compact",
                        swipeAnswer = prefs.getString("answerGesture", "Tap") == "Swipe", message = message),
                        style = style, preview = true) { action ->
                        when (action) {
                            CallControl.ANSWER, CallControl.ANSWER_VIDEO -> { phase = Call.STATE_ACTIVE; message = "" }
                            CallControl.MINIMIZE, CallControl.END, CallControl.DECLINE, CallControl.VOICEMAIL -> finish()
                            CallControl.MUTE -> muted = !muted
                            CallControl.HOLD -> phase = if (phase == Call.STATE_HOLDING) Call.STATE_ACTIVE else Call.STATE_HOLDING
                            CallControl.SILENCE -> message = "Ringer silenced"
                            CallControl.CLEAR_MESSAGE -> message = ""
                            CallControl.KEYPAD -> tray = "Keypad"
                            CallControl.AUDIO -> tray = "Audio"
                            CallControl.REPLY -> tray = "Reply"
                            CallControl.MORE -> tray = "More"
                            else -> Unit
                        }
                    }
                    when (tray) {
                        "Keypad" -> CallKeypad(style, tone = { phase == Call.STATE_ACTIVE }, close = { tray = "" },
                            profiles = (application as PhoneApp).dtmfProfiles, active = phase == Call.STATE_ACTIVE)
                        "Audio" -> Options("Call audio", listOf("Handset", "Speaker").map { label ->
                            (label + if (route == label) " · Current" else "") to { route = label }
                        }) { tray = "" }
                        "Reply" -> Options("Decline with a message", listOf("I can’t talk right now." to { finish() })) { tray = "" }
                        "More" -> Options("Call controls", listOf("Call keypad" to { tray = "Keypad" }, "Close preview" to { finish() })) { tray = "" }
                    }
                }
            }
        }
    }
}
