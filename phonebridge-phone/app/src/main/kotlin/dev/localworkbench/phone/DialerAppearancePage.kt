package dev.localworkbench.phone

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlin.math.roundToInt

private val mediaModes = setOf(Backdrop.IMAGE, Backdrop.VIDEO)
private fun Backdrop.mediaKey() = if (this == Backdrop.VIDEO) "dialer.video" else "dialer.image"

private fun MainActivity.releaseUnusedBackground(uri: String?) {
    if (uri == null || uri in app.book.prefs.all.values) return
    runCatching { contentResolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
}

@Composable
internal fun DialerAppearancePage(a: MainActivity, style: DialerStyle) {
    val prefs = a.app.book.prefs
    var picker by rememberSaveable { mutableStateOf("") }
    var reset by rememberSaveable { mutableStateOf(false) }
    var requestedMedia by rememberSaveable { mutableStateOf(Backdrop.IMAGE.name) }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val mode = Backdrop.valueOf(requestedMedia)
            val old = prefs.getString(mode.mediaKey(), null)
            runCatching {
                a.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                prefs.edit { putString(mode.mediaKey(), uri.toString()); putString("dialer.background", mode.name) }
                a.releaseUnusedBackground(old)
            }.onFailure { a.notice = "Could not keep access to that file. Choose another background." }
        }
    }
    fun chooseMedia(mode: Backdrop) {
        requestedMedia = mode.name
        document.launch(arrayOf(if (mode == Backdrop.VIDEO) "video/*" else "image/*"))
    }
    fun set(key: String, value: String) { prefs.edit { putString("dialer.$key", value) } }

    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        StyleHeading("Number entry")
        StyleGroup {
            StyleRow("Input layout", style.layout.label) { picker = "Input layout" }
        }
        if (style.layout != NumberLayout.TEXT) {
            StyleHeading("Keypad")
            StyleGroup {
                StyleRow("Key shape", style.shape.label) { picker = "Key shape" }
                StyleRule()
                StyleRow("Key size", style.size.label) { picker = "Key size" }
                StyleRule()
                Row(Modifier.fillMaxWidth().toggleable(value = style.letters, role = Role.Switch) {
                    prefs.edit { putBoolean("dialer.letters", it) }
                }.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Show key letters", Modifier.weight(1f))
                    Switch(checked = style.letters, onCheckedChange = null)
                }
            }
        }
        StyleHeading("Color")
        StyleGroup {
            Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly) {
                accentPresets.forEach { (name, color) ->
                    val selected = style.accent == color
                    Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                        .semantics { contentDescription = name }.selectable(selected, role = Role.RadioButton) { set("accent", color.hexCode()) },
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(31.dp).then(if (selected) Modifier.border(1.5.dp, scheme.onSurface, CircleShape) else Modifier)
                            .padding(3.dp).background(color, CircleShape))
                    }
                }
            }
            StyleRule()
            StyleRow("Custom accent", style.accent.hexCode()) { picker = "Custom accent" }
        }
        StyleHeading("Background")
        StyleGroup {
            StyleRow("Keypad background", style.backdrop.label) { picker = "Keypad background" }
            if (style.backdrop in mediaModes) {
                StyleRule()
                StyleRow(if (style.backdrop == Backdrop.VIDEO) "Choose another video" else "Choose another image", "") {
                    chooseMedia(style.backdrop)
                }
            }
            if (style.backdrop !in setOf(Backdrop.BLACK, Backdrop.THEME)) {
                StyleRule()
                var dim by remember(style.dim) { mutableFloatStateOf(style.dim.toFloat()) }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 9.dp)) {
                    Row { Text("Dim background", Modifier.weight(1f)); Text(dim.roundToInt().toString() + "%", color = scheme.onSurfaceVariant) }
                    Slider(value = dim, onValueChange = { dim = it }, valueRange = 0f..85f,
                        modifier = Modifier.semantics { contentDescription = "Background dimming" },
                        onValueChangeFinished = { prefs.edit { putInt("dialer.dim", dim.roundToInt()) } })
                }
            }
        }
        if (style.backdrop == Backdrop.WALLPAPER || style.backdrop == Backdrop.VIDEO) {
            Text(if (style.backdrop == Backdrop.WALLPAPER) "Uses your current Android home wallpaper, including live wallpapers."
                else "Your video loops silently while the keypad is open.", color = scheme.onSurfaceVariant,
                fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
        }
        TextButton(onClick = { reset = true }, modifier = Modifier.padding(top = 6.dp)) { Text("Restore dialer defaults") }
    }
    val choices = when (picker) {
        "Input layout" -> NumberLayout.entries.map { it.label to { set("layout", it.name) } }
        "Key shape" -> KeyShape.entries.map { it.label to { set("shape", it.name) } }
        "Key size" -> KeySize.entries.map { it.label to { set("size", it.name) } }
        "Keypad background" -> Backdrop.entries.map { mode -> mode.label to {
            if (mode in mediaModes && prefs.getString(mode.mediaKey(), null) == null) chooseMedia(mode)
            else set("background", mode.name)
        } }
        else -> emptyList()
    }
    val selected = when (picker) {
        "Input layout" -> style.layout.label
        "Key shape" -> style.shape.label
        "Key size" -> style.size.label
        else -> style.backdrop.label
    }
    if (choices.isNotEmpty()) AlertDialog(onDismissRequest = { picker = "" }, title = { Text(picker) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) { choices.forEach { (label, apply) ->
            Row(Modifier.fillMaxWidth().selectable(selected == label, role = Role.RadioButton) { picker = ""; apply() }
                .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected == label, onClick = null)
                Text(label, Modifier.padding(start = 12.dp))
            }
        } }
    }, confirmButton = { TextButton(onClick = { picker = "" }) { Text("Close") } })
    if (picker == "Custom accent") {
        var hex by rememberSaveable { mutableStateOf(style.accent.hexCode()) }
        val valid = parseAccent(hex)
        AlertDialog(onDismissRequest = { picker = "" }, title = { Text("Custom accent") }, text = {
            OutlinedTextField(hex, { hex = it }, label = { Text("Hex color") }, supportingText = { Text("Use six digits, for example #19BB42") },
                singleLine = true, isError = valid == null)
        }, confirmButton = { TextButton(enabled = valid != null, onClick = { valid?.let { set("accent", it.hexCode()) }; picker = "" }) { Text("Apply") } },
            dismissButton = { TextButton(onClick = { picker = "" }) { Text("Cancel") } })
    }
    if (reset) Confirm("Restore dialer defaults?", "Use the round keypad, green accent and AMOLED black background.", { reset = false }) {
        prefs.edit {
            prefs.all.keys.filter { it.startsWith("dialer.") }.forEach(::remove)
            putString("dialer.background", Backdrop.BLACK.name)
        }
        a.releaseUnusedBackground(style.image)
        a.releaseUnusedBackground(style.video)
    }
}

@Composable private fun StyleHeading(title: String) {
    Text(title, Modifier.padding(start = 9.dp, top = 14.dp, bottom = 5.dp), color = MaterialTheme.colorScheme.primary,
        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
}
@Composable private fun StyleGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp)).background(MaterialTheme.colorScheme.surfaceContainer),
        content = content)
}
@Composable private fun StyleRule() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
@Composable private fun StyleRow(title: String, value: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 16.sp)
        if (value.isNotEmpty()) Text(value, Modifier.widthIn(max = 145.dp).padding(start = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
}
