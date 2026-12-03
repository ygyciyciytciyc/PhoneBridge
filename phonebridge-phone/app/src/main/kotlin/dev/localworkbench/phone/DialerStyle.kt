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
import androidx.activity.ComponentActivity
import androidx.core.content.edit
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
        fun read(p: SharedPreferences, calls: Boolean = false): DialerStyle {
            val prefix = if (calls && !p.getBoolean("callStyle.linked", true)) "callStyle" else "dialer"
            val inherited = if (prefix == "callStyle") read(p) else null
            fun <T : Enum<T>> choice(key: String, options: List<T>, fallback: T) =
                options.find { it.name == p.getString("$prefix.$key", null) } ?: fallback
            return DialerStyle(
                choice("layout", NumberLayout.entries, inherited?.layout ?: NumberLayout.KEYPAD),
                choice("shape", KeyShape.entries, inherited?.shape ?: KeyShape.ROUND),
                choice("size", KeySize.entries, inherited?.size ?: KeySize.CLASSIC),
                p.getBoolean("$prefix.letters", inherited?.letters ?: true),
                choice("background", Backdrop.entries, inherited?.backdrop ?: if (p.contains("theme")) Backdrop.THEME else Backdrop.BLACK),
                parseAccent(p.getString("$prefix.accent", null).orEmpty()) ?: inherited?.accent ?: defaultAccent,
                p.getInt("$prefix.dim", inherited?.dim ?: 35).coerceIn(0, 85),
                p.getString("$prefix.image", null), p.getString("$prefix.video", null)
            )
        }

        fun importLegacyCallBackground(p: SharedPreferences) {
            if (p.contains("callStyle.migrated")) return
            val videoUri = p.getString("videoBackground", null)?.takeIf(String::isNotBlank)
            val photoUri = p.getString("photoBackground", null)?.takeIf(String::isNotBlank)
            p.edit {
                if ((videoUri != null || photoUri != null) && !p.contains("callStyle.background")) {
                    read(p).copy(backdrop = if (videoUri != null) Backdrop.VIDEO else Backdrop.IMAGE,
                        image = photoUri, video = videoUri, dim = if (videoUri != null) 35 else 53).storeForCalls(this)
                    putBoolean("callStyle.linked", false)
                }
                putBoolean("callStyle.migrated", true)
            }
        }
    }

    private fun storeForCalls(edit: SharedPreferences.Editor) = with(edit) {
        putString("callStyle.layout", layout.name)
        putString("callStyle.shape", shape.name)
        putString("callStyle.size", size.name)
        putBoolean("callStyle.letters", letters)
        putString("callStyle.background", backdrop.name)
        putString("callStyle.accent", accent.hexCode())
        putInt("callStyle.dim", dim)
        putString("callStyle.image", image)
        putString("callStyle.video", video)
    }

    fun linkCalls(p: SharedPreferences, linked: Boolean) = p.edit {
        if (!linked && !p.contains("callStyle.background")) storeForCalls(this)
        putBoolean("callStyle.linked", linked)
    }
}

@Composable
internal fun rememberPhoneStyle(prefs: SharedPreferences, calls: Boolean = false): DialerStyle {
    var style by remember(prefs, calls) { mutableStateOf(DialerStyle.read(prefs, calls)) }
    DisposableEffect(prefs, calls) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "theme" || key.startsWith("dialer.") || (calls && key.startsWith("callStyle.")))
                style = DialerStyle.read(prefs, calls)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return style
}

@Composable
internal fun DialerSurface(a: MainActivity, content: @Composable (DialerStyle) -> Unit) {
    val style = rememberPhoneStyle(a.app.book.prefs)
    PhoneStyleSurface(a, style, a.page == "Keypad", unavailable = {
        a.notice = "Background unavailable. Choose another file in Dialer appearance."
    }) { content(style) }
}

@Composable
internal fun PhoneStyleSurface(activity: ComponentActivity, style: DialerStyle, showBackdrop: Boolean,
    carrierVideo: Boolean = false, unavailable: () -> Unit, content: @Composable () -> Unit) {
    val useTheme = style.backdrop == Backdrop.THEME && !carrierVideo
    val base = if (useTheme) MaterialTheme.colorScheme else darkColorScheme(
        background = Color.Black, surface = Color(0xff151719), surfaceContainer = Color(0xff202325),
        onBackground = Color(0xfff5f6f7), onSurface = Color(0xfff5f6f7), onSurfaceVariant = Color(0xffb4b8bc),
        outlineVariant = Color(0xff383c3e)
    )
    val light = base.background.luminance() > .5f
    val emphasis = lerp(style.accent, if (light) Color.Black else Color.White, if (light) .52f else .43f)
    val scheme = base.copy(primary = emphasis, onPrimary = if (light) Color.White else Color.Black)
    val wallpaper = showBackdrop && style.backdrop == Backdrop.WALLPAPER
    DisposableEffect(activity, wallpaper, light, base.background) {
        val window = activity.window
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
            if (showBackdrop) DialerBackdrop(style, unavailable)
            else Box(Modifier.fillMaxSize().background(base.background))
            content()
        }
    }
}
