package dev.localworkbench.phone

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*

@Composable
internal fun DialerNavigation(page: String, style: DialerStyle, navigate: (String) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val light = palette.background.luminance() > .5f
    val shell = if (light) palette.surfaceContainer else Color(0xff111315)
    Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
        .padding(horizontal = 18.dp, vertical = 7.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 470.dp).fillMaxWidth().clip(CircleShape)
            .background(Brush.verticalGradient(listOf(lerp(shell, palette.onSurface, .05f), shell)))
            .border(.75.dp, palette.onSurface.copy(alpha = .14f), CircleShape)
            .selectableGroup().padding(horizontal = 7.dp, vertical = 5.dp)) {
            tabs.forEach { (label, icon) ->
                val active = page == label
                val color = if (active) palette.primary else palette.onSurface
                Column(Modifier.weight(1f).clip(CircleShape)
                    .background(if (active) lerp(shell, style.accent, if (light) .22f else .16f) else Color.Transparent)
                    .selectable(active, role = Role.Tab) { navigate(label) }
                    .heightIn(min = 49.dp).padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Glyph(icon, null, color, 21)
                    Spacer(Modifier.height(3.dp))
                    Text(label, color = color, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
internal fun DialerKeypad(a: MainActivity, style: DialerStyle, people: List<PersonRow>, pick: (PersonRow) -> Unit) {
    val matches = remember(people, a.dial) {
        if (a.dial.isEmpty()) emptyList() else people.asSequence().filter { matchPerson(it.name, it.number, a.dial) }.take(3).toList()
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, 450.dp)
        val hasKeys = style.layout != NumberLayout.TEXT
        val tallScreenScale = 1f + ((maxHeight / width - 1.42f) * .18f).coerceIn(0f, .09f)
        val diameter = minOf(width * .218f * style.size.scale * tallScreenScale, maxHeight * .149f).coerceIn(48.dp, 98.dp)
        val actionSize = (diameter * .92f).coerceIn(55.dp, 83.dp)
        val gap = (diameter * .095f).coerceIn(4.dp, 11.dp) + ((maxHeight - width * 1.6f) * .075f).coerceIn(0.dp, 9.dp)
        val suggestionHeight = if (matches.isEmpty()) 0.dp else 42.dp
        val minHeight = 82.dp + suggestionHeight + actionSize + if (hasKeys) diameter * 4 + gap * 3 + 14.dp else 8.dp
        Column(Modifier.width(width).verticalScroll(rememberScrollState()).height(maxOf(maxHeight, minHeight)),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(if (hasKeys) .75f else .9f))
            NumberDisplay(a, style)
            if (matches.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().height(suggestionHeight).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                    matches.forEach { person -> TextButton(onClick = { pick(person) }) { Text(person.name, maxLines = 1) } }
                }
            }
            Spacer(Modifier.weight(if (hasKeys) .9f else .36f))
            val rowModifier = Modifier.fillMaxWidth(.86f)
            if (hasKeys) {
                listOf("123", "456", "789", "*0#").forEachIndexed { index, row ->
                    if (index > 0) Spacer(Modifier.height(gap))
                    Row(rowModifier) { row.forEach { digit ->
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            DialKey(digit, diameter, style, onClick = { a.appendDigits(digit.toString()); a.keyTone(digit) },
                                onHold = {
                                    when (digit) {
                                        '0' -> a.appendDigits("+")
                                        '1' -> a.voicemail()
                                        in '2'..'9' -> {
                                            val assigned = a.app.book.prefs.getString("speed/$digit", null)
                                            if (assigned.isNullOrBlank()) {
                                                a.page = "Speed dial"
                                                a.notice = "Assign a number to key $digit"
                                            } else a.call(assigned)
                                        }
                                        else -> a.appendDigits(digit.toString())
                                    }
                                })
                        }
                    } }
                }
                Spacer(Modifier.height((gap * 1.65f).coerceAtLeast(9.dp)))
            }
            Row(rowModifier, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    IconButton(onClick = { a.call(a.dial, true) }, enabled = a.dial.isNotEmpty()) {
                        Glyph(R.drawable.dial_video, "Video call", size = 26)
                    }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    val accent = style.accent
                    Box(Modifier.size(actionSize).drawBehind {
                        drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = .20f), Color.Transparent),
                            radius = size.minDimension * .71f), radius = size.minDimension * .71f)
                    }.clip(CircleShape)
                        .background(Brush.linearGradient(listOf(lerp(accent, Color.White, .31f), accent, lerp(accent, Color.Black, .26f))))
                        .border(.6.dp, lerp(accent, Color.White, .40f), CircleShape)
                        .clickable(role = Role.Button) { a.call(a.dial) }, contentAlignment = Alignment.Center) {
                        Glyph(R.drawable.i_call, "Call", if (accent.luminance() > .6f) Color(0xff102018) else Color.White,
                            (actionSize.value * .47f).toInt())
                    }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(48.dp).clip(CircleShape).combinedClickable(role = Role.Button, onClick = a::deleteDigit,
                        onLongClickLabel = "Clear number", onLongClick = { a.dial = "" }), contentAlignment = Alignment.Center) {
                        Glyph(R.drawable.dial_erase, "Delete digit", size = 27)
                    }
                }
            }
            Spacer(Modifier.weight(if (hasKeys) .40f else 1.5f))
        }
    }
}

@Composable
private fun NumberDisplay(a: MainActivity, style: DialerStyle) {
    val colors = MaterialTheme.colorScheme
    val size = when (a.dial.length) { in 0..15 -> 36.sp; in 16..22 -> 25.sp; else -> 20.sp }
    val type = TextStyle(color = colors.onSurface, fontSize = size, fontWeight = FontWeight.Normal, textAlign = TextAlign.Center,
        textDirection = TextDirection.Ltr, letterSpacing = (-.5).sp)
    if (style.layout == NumberLayout.KEYPAD) {
        var actions by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxWidth().heightIn(min = 54.dp).combinedClickable(onClick = {}, onLongClick = { actions = true }),
            contentAlignment = Alignment.Center) {
            Text(a.dial.ifEmpty { "Enter number" }, style = type, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (a.dial.isEmpty()) colors.onSurfaceVariant else colors.onSurface)
        }
        if (actions) Options("Phone number", listOf("Copy" to { a.copy(a.dial) }, "Paste" to a::paste,
            "Add to contacts" to { a.addContact(a.dial) })) { actions = false }
    } else {
        val keyboard = LocalSoftwareKeyboardController.current
        val focus = LocalFocusManager.current
        var focused by remember { mutableStateOf(false) }
        DisposableEffect(a) { onDispose { a.focusNumberEditor(false) } }
        val shape = RoundedCornerShape(18.dp)
        BasicTextField(value = a.dialEntry, onValueChange = a::editNumber,
            modifier = Modifier.fillMaxWidth(.94f).onFocusChanged {
                if (focused != it.isFocused) { focused = it.isFocused; a.focusNumberEditor(focused) }
            }.semantics { contentDescription = "Phone number" },
            textStyle = type, cursorBrush = SolidColor(colors.primary), singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); focus.clearFocus() }),
            decorationBox = { input ->
                Box(Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(shape).background(colors.surfaceContainer)
                    .border(1.dp, if (focused) colors.primary else colors.outlineVariant, shape).padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center) {
                    if (a.dial.isEmpty()) Text("Enter number", color = colors.onSurfaceVariant, fontSize = 22.sp)
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { input() }
                }
            })
    }
}

@Composable
internal fun DialKey(digit: Char, diameter: Dp, style: DialerStyle, onClick: () -> Unit, onHold: (() -> Unit)? = null, enabled: Boolean = true) {
    val scheme = MaterialTheme.colorScheme
    val light = scheme.background.luminance() > .5f
    val shape = if (style.shape == KeyShape.SQUARE) RoundedCornerShape(26) else CircleShape
    val painted = style.shape != KeyShape.FLAT
    val fill = if (light) listOf(Color(0xfffcfcfe), Color(0xffe6e8ed), Color(0xffe3e5e9))
        else listOf(Color(0xff24282a), Color(0xff131618), Color(0xff0d0f10))
    val edge = Brush.linearGradient(listOf(scheme.onSurface.copy(alpha = .13f), scheme.onSurface.copy(alpha = .025f)))
    val surface = if (painted) Modifier.background(Brush.linearGradient(fill)).border(.7.dp, edge, shape) else Modifier
    val legend = when (digit) { '0' -> if (onHold != null) "+" else ""; in '2'..'9' -> keyLetters[digit.digitToInt()]; else -> "" }
    val longLabel = when (digit) { '0' -> "Enter plus"; '1' -> "Voicemail"; in '2'..'9' -> "Speed dial $digit"; else -> null }
    Column(Modifier.size(diameter).clip(shape).then(surface).combinedClickable(enabled = enabled, role = Role.Button,
        onLongClickLabel = longLabel.takeIf { onHold != null }, onLongClick = onHold, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(digit.toString(), color = scheme.onSurface, fontSize = (diameter.value * .46f).sp,
            lineHeight = (diameter.value * .50f).sp, fontWeight = FontWeight.Normal, maxLines = 1)
        if (style.letters && legend.isNotEmpty()) Text(legend, color = scheme.onSurfaceVariant,
            fontSize = (diameter.value * .137f).sp, lineHeight = (diameter.value * .16f).sp,
            letterSpacing = 1.1.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
