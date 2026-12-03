package dev.localworkbench.phone

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

@Composable
internal fun CallKeypad(style: DialerStyle, tone: (Char) -> Boolean, close: () -> Unit) {
    // A draft may contain a PIN. Keep it only while this call's keypad is open.
    var digits by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val currentTone by rememberUpdatedState(tone)
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) sending = false }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(sending) {
        if (sending) {
            while (digits.isNotEmpty() && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                if (!currentTone(digits.first())) break
                digits = digits.drop(1)
                // PhoneService ends each tone after 150 ms. Leave a gap between successive tones.
                delay(240)
            }
            sending = false
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Call keypad") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (style.layout != NumberLayout.KEYPAD) {
                OutlinedTextField(digits, { value -> digits = dialString(value).filter { it in "0123456789*#" } },
                    Modifier.fillMaxWidth(), readOnly = sending, label = { Text("Touch tones") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done))
                TextButton(enabled = sending || digits.isNotEmpty(), onClick = { sending = !sending }) {
                    Text(if (sending) "Stop sending" else "Send tones")
                }
            }
            if (style.layout != NumberLayout.TEXT) {
                listOf("123", "456", "789", "*0#").forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        row.forEach { digit -> DialKey(digit, (55.dp * style.size.scale).coerceAtLeast(48.dp), style,
                            enabled = !sending, onClick = { currentTone(digit) }) }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Done") } })
}
