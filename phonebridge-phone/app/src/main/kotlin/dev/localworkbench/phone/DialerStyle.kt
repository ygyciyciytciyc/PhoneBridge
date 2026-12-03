package dev.localworkbench.phone

import android.content.SharedPreferences
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.core.graphics.drawable.toDrawable

internal enum class NumberLayout(val label: String) {
    KEYPAD("Keypad"), BOTH("Keypad and text field"), TEXT("Text field only")
}
internal enum class KeyShape(val label: String) {
    ROUND("Round"), SQUARE("Rounded square"), FLAT("Borderless")
}
internal enum class KeySize(val label: String, val scale: Float) {
    COMPACT("Compact", .84f), CLASSIC("Classic", 1f), LARGE("Large", 1.14f)
}
internal enum class Backdrop(val label: String) {
    BLACK("AMOLED black"), THEME("App theme"), AURORA("Animated aurora"),
    WALLPAPER("System wallpaper"), IMAGE("Photo or GIF"), VIDEO("Looping video")
}

internal val defaultAccent = Color(0xff19bb42)
internal val accentPresets = linkedMapOf(
    "Green" to defaultAccent, "Mint" to Color(0xff46d7b1), "Blue" to Color(0xff5096ff),
    "Violet" to Color(0xffb18aff), "Rose" to Color(0xfff279a9), "Amber" to Color(0xffffb746)
)
internal fun parseAccent(text: String): Color? {
    val hex = text.trim().removePrefix("#")
    if (hex.length != 6 || !hex.all { it in "0123456789abcdefABCDEF" }) return null
    return Color((0xff000000L or hex.toLong(16)).toInt())
}
internal fun Color.hexCode() = "#%06X".format(java.util.Locale.ROOT, toArgb() and 0xffffff)

internal data class DialerStyle(
    val layout: NumberLayout, val shape: KeyShape, val size: KeySize, val letters: Boolean,
    val backdrop: Backdrop, val accent: Color, val dim: Int, val image: String?, val video: String?
) {
    companion object {
        fun read(p: SharedPreferences): DialerStyle {
            fun <T : Enum<T>> choice(key: String, options: List<T>, fallback: T) =
                options.find { it.name == p.getString("dialer.$key", null) } ?: fallback
            return DialerStyle(
                choice("layout", NumberLayout.entries, NumberLayout.KEYPAD),
                choice("shape", KeyShape.entries, KeyShape.ROUND),
                choice("size", KeySize.entries, KeySize.CLASSIC), p.getBoolean("dialer.letters", true),
                choice("background", Backdrop.entries, if (p.contains("theme")) Backdrop.THEME else Backdrop.BLACK),
                parseAccent(p.getString("dialer.accent", null).orEmpty()) ?: defaultAccent,
                p.getInt("dialer.dim", 35).coerceIn(0, 85), p.getString("dialer.image", null), p.getString("dialer.video", null)
            )
        }
    }
}

@Composable
internal fun DialerSurface(a: MainActivity, content: @Composable (DialerStyle) -> Unit) {
    val prefs = a.app.book.prefs
    var style by remember(prefs) { mutableStateOf(DialerStyle.read(prefs)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "theme" || key.startsWith("dialer.")) style = DialerStyle.read(prefs)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val useTheme = style.backdrop == Backdrop.THEME
    val base = if (useTheme) MaterialTheme.colorScheme else darkColorScheme(
        background = Color.Black, surface = Color(0xff151719), surfaceContainer = Color(0xff202325),
        onBackground = Color(0xfff5f6f7), onSurface = Color(0xfff5f6f7), onSurfaceVariant = Color(0xffb4b8bc),
        outlineVariant = Color(0xff383c3e)
    )
    val light = base.background.luminance() > .5f
    val emphasis = lerp(style.accent, if (light) Color.Black else Color.White, if (light) .52f else .43f)
    val scheme = base.copy(primary = emphasis, onPrimary = if (light) Color.White else Color.Black)
    val keypad = a.page == "Keypad"
    val wallpaper = keypad && style.backdrop == Backdrop.WALLPAPER
    DisposableEffect(a, wallpaper, light, base.background) {
        val window = a.window
        val flag = WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
        if (wallpaper) {
            window.setBackgroundDrawable(android.graphics.Color.TRANSPARENT.toDrawable())
            window.attributes = window.attributes.apply { setWallpaperTouchEventsEnabled(false) }
            window.addFlags(flag)
        } else {
            window.clearFlags(flag)
            window.setBackgroundDrawable(base.background.toArgb().toDrawable())
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        onDispose { if (wallpaper) window.clearFlags(flag) }
    }
    MaterialTheme(colorScheme = scheme) {
        Box(Modifier.fillMaxSize()) {
            if (keypad) DialerBackdrop(style) { a.notice = "Background unavailable. Choose another file in Dialer appearance." }
            else Box(Modifier.fillMaxSize().background(base.background))
            content(style)
        }
    }
}
