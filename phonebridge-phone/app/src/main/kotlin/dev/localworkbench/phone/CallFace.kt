package dev.localworkbench.phone

import android.telecom.Call
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

internal enum class CallControl {
    MINIMIZE, CALLS, ANSWER, ANSWER_VIDEO, DECLINE, SILENCE, REPLY, VOICEMAIL, END,
    MUTE, KEYPAD, AUDIO, VIDEO, HOLD, MORE, CAMERA, FLIP, CLEAR_MESSAGE
}

internal data class CallFaceState(
    val name: String, val number: String, val state: Int,
    val photo: String? = null, val reputation: Reputation? = null, val seconds: Long = 0,
    val muted: Boolean = false, val video: Boolean = false, val offeredVideo: Boolean = false,
    val cameraOn: Boolean = false, val canHold: Boolean = false, val canVideo: Boolean = false,
    val canReply: Boolean = false, val calls: Int = 1, val compact: Boolean = false,
    val swipeAnswer: Boolean = false, val message: String = "", val contactNote: String = ""
) {
    val incoming get() = state == Call.STATE_RINGING || state == Call.STATE_SIMULATED_RINGING
    val status get() = if (state == Call.STATE_ACTIVE) "In call  ·  " + elapsedLabel(seconds) else phaseLabel(state)
}

@Composable
internal fun CallFace(call: CallFaceState, style: DialerStyle, preview: Boolean = false, act: (CallControl) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val foreground = palette.onSurface
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { act(CallControl.MINIMIZE) }) {
                Glyph(if (preview) R.drawable.i_back else R.drawable.call_minimize,
                    if (preview) "Close preview" else "Minimize", foreground)
            }
            if (preview) Text("Call preview", color = foreground, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            if (call.calls > 1) TextButton(onClick = { act(CallControl.CALLS) }) { Text("Calls (" + call.calls + ")") }
            if (call.video) IconButton(onClick = { act(CallControl.MORE) }) { Glyph(R.drawable.call_options, "More", foreground) }
        }
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val wide = maxWidth > 530.dp && maxWidth > maxHeight * 1.2f
            val short = maxHeight < 460.dp
            val content = Modifier.widthIn(max = if (wide) 940.dp else 460.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
            if (wide) {
                Row(content.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { CallerIdentity(call, style, small = true) }
                    Box(Modifier.weight(1.15f), contentAlignment = Alignment.Center) { CallCommands(call, style, act) }
                }
            } else {
                Column(content.padding(bottom = 20.dp), verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.height(3.dp))
                    CallerIdentity(call, style, small = short)
                    Spacer(Modifier.height(if (call.video) 6.dp else 18.dp))
                    CallCommands(call, style, act)
                }
            }
        }
    }
}

@Composable
private fun CallerIdentity(call: CallFaceState, style: DialerStyle, small: Boolean) {
    val palette = MaterialTheme.colorScheme
    if (call.video) {
        Column(Modifier.clip(RoundedCornerShape(18.dp)).background(Color.Black.copy(alpha = .73f))
            .padding(horizontal = 16.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(call.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            Text(call.status, color = Color(0xffe6e9e9), fontSize = 13.sp)
            if (call.incoming && call.contactNote.isNotEmpty()) Text(call.contactNote, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    val media = style.backdrop !in setOf(Backdrop.BLACK, Backdrop.THEME)
    val textShadow = if (media) Shadow(Color.Black, blurRadius = 9f) else null
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (call.incoming || !call.compact) {
            val portrait = if (small) 66.dp else if (call.incoming) 112.dp else 86.dp
            val ink = palette.primary
            val core = lerp(palette.surface, style.accent, .10f)
            Box(Modifier.size(portrait * 1.34f).background(Brush.radialGradient(listOf(
                style.accent.copy(alpha = .28f), style.accent.copy(alpha = .10f), Color.Transparent)), CircleShape),
                contentAlignment = Alignment.Center) {
                Box(Modifier.size(portrait * 1.13f).border(.7.dp, ink.copy(alpha = .18f), CircleShape), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(portrait).clip(CircleShape).background(Brush.linearGradient(listOf(
                        lerp(core, style.accent, .18f), core))).border(.8.dp, ink.copy(alpha = .38f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        if (call.photo != null) Photo(call.photo, call.name, portrait.value.toInt() - 3)
                        else {
                            val initials = call.name.split(' ').mapNotNull { it.firstOrNull()?.takeIf(Char::isLetter) }.take(2).joinToString("").uppercase()
                            if (initials.isEmpty() || call.name == "Private caller") Glyph(R.drawable.dial_person, null, ink, (portrait.value * .40f).toInt())
                            else Text(initials, color = ink, fontSize = (portrait.value * .36f).sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
            Spacer(Modifier.height(if (small) 6.dp else 12.dp))
        }
        Row(Modifier.clip(CircleShape).background(lerp(palette.surface, style.accent, .11f))
            .padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(palette.primary, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(call.status, color = palette.primary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(9.dp))
        Text(call.name, color = palette.onSurface, fontWeight = FontWeight.Medium, fontSize = if (small) 29.sp else 37.sp,
            lineHeight = if (small) 33.sp else 41.sp, letterSpacing = (-1).sp, maxLines = 2,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, style = LocalTextStyle.current.copy(shadow = textShadow))
        if (call.number.isNotBlank() && call.number != call.name) Text(call.number, Modifier.padding(top = 4.dp),
            color = if (media) palette.onSurface else palette.onSurfaceVariant, fontSize = 17.sp, textAlign = TextAlign.Center,
            style = LocalTextStyle.current.copy(shadow = textShadow, textDirection = TextDirection.Ltr))
        if (call.incoming && call.contactNote.isNotEmpty()) {
            Surface(shape = RoundedCornerShape(12.dp), color = palette.surfaceContainerHigh, modifier = Modifier.padding(top = 8.dp)) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                    Text("Contact note", color = palette.primary, style = MaterialTheme.typography.labelSmall)
                    Text(call.contactNote, color = palette.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        call.reputation?.let { reputation ->
            Text(reputation.label + if (reputation.level > 0) " · Spam warning" else "", Modifier.padding(top = 6.dp),
                color = if (reputation.level > 0) palette.error else palette.onSurface,
                style = LocalTextStyle.current.copy(shadow = textShadow), textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun CallCommands(call: CallFaceState, style: DialerStyle, act: (CallControl) -> Unit) {
    val palette = MaterialTheme.colorScheme
    val dock = palette.surface.copy(alpha = if (call.video) .91f else .97f)
    Column(Modifier.widthIn(max = 430.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (call.message.isNotBlank()) TextButton(onClick = { act(CallControl.CLEAR_MESSAGE) }) {
            Text(call.message, color = palette.onSurface, textAlign = TextAlign.Center)
        }
        if (call.incoming) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                CallButton(R.drawable.i_hang, "Decline", style, fill = Red, primary = true) { act(CallControl.DECLINE) }
                if (call.swipeAnswer) SwipeAnswer(style) { act(CallControl.ANSWER) }
                else CallButton(R.drawable.i_call, "Answer", style, fill = style.accent, primary = true) { act(CallControl.ANSWER) }
                if (call.offeredVideo) CallButton(R.drawable.dial_video, "Answer video", style, fill = Blue, primary = true) { act(CallControl.ANSWER_VIDEO) }
            }
            Spacer(Modifier.height(20.dp))
            Row(Modifier.clip(CircleShape).background(dock).border(.7.dp, palette.outlineVariant, CircleShape)
                .horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.Center) {
                CallLink(R.drawable.call_silence, "Silence") { act(CallControl.SILENCE) }
                if (call.canReply) CallLink(R.drawable.call_reply, "Reply") { act(CallControl.REPLY) }
                CallLink(R.drawable.call_voicemail, "Voicemail") { act(CallControl.VOICEMAIL) }
            }
        } else {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(30.dp)).background(dock)
                .border(.75.dp, palette.outlineVariant.copy(alpha = .70f), RoundedCornerShape(30.dp))
                .padding(horizontal = 6.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallButton(if (call.muted) R.drawable.call_muted else R.drawable.call_mute,
                        if (call.muted) "Unmute" else "Mute", style, selected = call.muted) { act(CallControl.MUTE) }
                    if (call.video) {
                        CallButton(R.drawable.dial_video, if (call.cameraOn) "Camera off" else "Camera on", style,
                            selected = call.cameraOn) { act(CallControl.CAMERA) }
                        CallButton(R.drawable.call_flip, "Flip camera", style, enabled = call.cameraOn) { act(CallControl.FLIP) }
                    } else CallButton(R.drawable.dial_keypad, "Keypad", style) { act(CallControl.KEYPAD) }
                    CallButton(R.drawable.call_audio, "Audio", style) { act(CallControl.AUDIO) }
                }
                if (!call.video) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CallButton(R.drawable.dial_video, "Video", style, enabled = call.canVideo) { act(CallControl.VIDEO) }
                    val held = call.state == Call.STATE_HOLDING
                    CallButton(if (held) R.drawable.call_resume else R.drawable.call_hold, if (held) "Resume" else "Hold", style,
                        enabled = call.canHold, selected = held) { act(CallControl.HOLD) }
                    CallButton(R.drawable.call_options, "More", style) { act(CallControl.MORE) }
                }
            }
            Spacer(Modifier.height(15.dp))
            CallButton(R.drawable.i_hang, "End call", style, fill = Red, primary = true) { act(CallControl.END) }
        }
    }
}

@Composable private fun CallLink(icon: Int, label: String, action: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurface
    Row(Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = action).heightIn(min = 48.dp)
        .padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, null, color, 17)
        Spacer(Modifier.width(5.dp))
        Text(label, color = color, fontSize = 13.sp)
    }
}

@Composable private fun CallButton(icon: Int, label: String, style: DialerStyle, fill: Color? = null,
    enabled: Boolean = true, selected: Boolean = false, primary: Boolean = false, action: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val diameter = ((if (primary) 70.dp else 53.dp) * style.size.scale).coerceAtLeast(48.dp)
    val shape = if (style.shape == KeyShape.SQUARE) RoundedCornerShape(27) else CircleShape
    val base = fill ?: if (selected) lerp(palette.surface, style.accent, .35f) else palette.surfaceContainer
    val paint = style.shape != KeyShape.FLAT || primary || selected
    val foreground = when {
        !enabled -> palette.onSurface.copy(alpha = .36f)
        fill != null -> if (fill.luminance() > .58f) Color(0xff102018) else Color.White
        selected -> palette.primary
        else -> palette.onSurface
    }
    val shapeFill = if (paint) Modifier.background(Brush.linearGradient(listOf(
        lerp(base, Color.White, if (primary) .24f else .045f), base, lerp(base, Color.Black, .13f))))
        .border(.7.dp, (fill ?: palette.onSurface).let { lerp(it, Color.White, .30f) }.copy(alpha = if (primary) .65f else .12f), shape)
    else Modifier
    Column(Modifier.widthIn(min = diameter + 5.dp).clip(RoundedCornerShape(17.dp)).clickable(enabled = enabled, role = Role.Button, onClick = action)
        .padding(horizontal = 2.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(diameter).clip(shape).then(shapeFill), contentAlignment = Alignment.Center) {
            Glyph(icon, null, foreground, (diameter.value * .44f).roundToInt())
        }
        Text(label, Modifier.padding(top = 4.dp), fontSize = 13.sp, lineHeight = 16.sp,
            color = if (enabled) palette.onSurface else palette.onSurface.copy(alpha = .50f), maxLines = 2, textAlign = TextAlign.Center)
    }
}

@Composable private fun SwipeAnswer(style: DialerStyle, answer: () -> Unit) {
    val latest by rememberUpdatedState(answer)
    val threshold = with(LocalDensity.current) { 42.dp.toPx() }
    var distance by remember { mutableFloatStateOf(0f) }
    val shape = if (style.shape == KeyShape.SQUARE) RoundedCornerShape(20.dp) else CircleShape
    val ink = if (style.accent.luminance() > .58f) Color.Black else Color.White
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.width(110.dp * style.size.scale).height(62.dp * style.size.scale).clip(shape)
            .background(lerp(style.accent, Color.Black, .25f))
            .semantics { role = Role.Button; contentDescription = "Swipe to answer"; onClick(label = "Answer") { latest(); true } }
            .pointerInput(threshold) {
                detectHorizontalDragGestures(onDragStart = { distance = 0f }, onDragCancel = { distance = 0f },
                    onDragEnd = { if (distance >= threshold) latest(); distance = 0f }) { change, delta ->
                    distance = (distance + delta).coerceIn(0f, threshold * 1.2f)
                    change.consume()
                }
            }, contentAlignment = Alignment.Center) {
            Row(Modifier.offset { IntOffset((distance * .4f).roundToInt(), 0) }, verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.i_call, null, ink, 26)
                Text(" ›", color = ink, fontSize = 25.sp)
            }
        }
        Text("Swipe to answer", Modifier.padding(top = 5.dp), color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp)
    }
}
