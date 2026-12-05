package dev.localworkbench.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

internal fun screenGesture(message: JSONObject, bounds: Rect): GestureDescription? {
    val strokes = message.optJSONArray("strokes") ?: return null
    val duration = message.optLong("duration", 0)
    if (bounds.isEmpty || duration !in 1..3000 || strokes.length() !in 1..5) return null
    val gesture = GestureDescription.Builder()
    for (s in 0 until strokes.length()) {
        val points = strokes.optJSONArray(s) ?: return null
        if (points.length() !in 1..64) return null
        val path = Path()
        for (i in 0 until points.length()) {
            val point = points.optJSONArray(i) ?: return null
            val x = point.optDouble(0)
            val y = point.optDouble(1)
            if (point.length() != 2 || x !in 0.0..1.0 || y !in 0.0..1.0) return null
            val px = (bounds.left + x * (bounds.width() - 1)).toFloat()
            val py = (bounds.top + y * (bounds.height() - 1)).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        gesture.addStroke(GestureDescription.StrokeDescription(path, 0, duration))
    }
    return gesture.build()
}

class ScreenInputService : AccessibilityService() {
    private val app get() = application as Bridge
    private var systemPrompt = false
    override fun onServiceConnected() {
        app.screenInput.value = this
        app.refresh()
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        systemPrompt = pkg == "android" || pkg == "com.android.systemui" || pkg == "com.android.settings" ||
            pkg.endsWith(".permissioncontroller") || pkg.endsWith(".packageinstaller") || pkg.contains(".biometrics.")
    }
    override fun onInterrupt() {}
    override fun onDestroy() {
        if (app.screenInput.value === this) {
            app.screenInput.value = null
            app.screenService?.inputDisabled()
            app.refresh()
        }
        super.onDestroy()
    }
    internal fun applyInput(message: JSONObject, bounds: Rect) {
        if (systemPrompt || app.screenService?.inputAllowed(message.optInt("epoch", -1)) != true) return
        when (message.optString("op")) {
            "gesture" -> screenGesture(message, bounds)?.let { dispatchGesture(it, null, null) }
            "nav" -> when (message.optString("action")) {
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            }
            "text", "key" -> {
                val method = inputMethod
                val editor = method?.currentInputEditorInfo
                val connection = method?.currentInputConnection
                val type = editor?.inputType ?: 0
                val variation = type and InputType.TYPE_MASK_VARIATION
                val password = when (type and InputType.TYPE_MASK_CLASS) {
                    InputType.TYPE_CLASS_TEXT -> variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
                    InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                    else -> false
                }
                if (password) return
                if (message.optString("op") == "text") {
                    val text = message.optString("text")
                    if (text.length in 1..1024) connection?.commitText(text, 1, null)
                } else {
                    val code = message.optInt("code", -1)
                    if (code !in keys) return
                    if (connection != null && editor != null) {
                        val now = SystemClock.uptimeMillis()
                        val meta = message.optInt("meta") and (KeyEvent.META_SHIFT_ON or KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON)
                        connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta))
                        connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta))
                    } else navigation[code]?.let { performGlobalAction(it) }
                }
            }
        }
    }
    private companion object {
        val navigation = mapOf(KeyEvent.KEYCODE_DPAD_UP to GLOBAL_ACTION_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN to GLOBAL_ACTION_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT to GLOBAL_ACTION_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT to GLOBAL_ACTION_DPAD_RIGHT, KeyEvent.KEYCODE_ENTER to GLOBAL_ACTION_DPAD_CENTER)
        val keys = navigation.keys + setOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN) +
            (KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z)
    }
}
