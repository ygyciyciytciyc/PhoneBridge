package dev.localworkbench.phone

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun DtmfPicker(store: DtmfProfileStore, tone: (Char) -> Boolean, close: () -> Unit) {
    var profile by remember { mutableStateOf<DtmfProfile?>(null) }
    val selected = profile
    if (selected == null) {
        AlertDialog(onDismissRequest = close, title = { Text("DTMF profiles") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { DtmfProfileList(store) { profile = it } } },
            confirmButton = { TextButton(onClick = close) { Text("Back to keypad") } })
    } else {
        key(selected.id) { PlaybackDialog(selected, tone, close) }
    }
}

@Composable
private fun PlaybackDialog(profile: DtmfProfile, tone: (Char) -> Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val currentTone by rememberUpdatedState(tone)
    val currentClose by rememberUpdatedState(close)
    var job by remember { mutableStateOf<Job?>(null) }
    var stepIndex by remember { mutableIntStateOf(0) }
    var gate by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    val step = profile.steps[stepIndex]
    val waiting = gate
    // Each gate owns its input and completion. Nothing is saved across runs or activity recreation.
    var privateDigits by remember(waiting) { mutableStateOf("") }

    fun dismiss() { job?.cancel(); currentClose() }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) dismiss() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); job?.cancel() }
    }
    fun start() {
        if (job != null) return
        job = scope.launch {
            val sent = playDtmfProfile(profile, canSend = {
                owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }, tone = { currentTone(it) }, onStep = { stepIndex = it }, awaitUser = {
                val request = CompletableDeferred<String>()
                gate = request
                try { request.await() } finally { gate = null }
            })
            result = if (sent) "Profile complete" else "Playback stopped"
        }
    }

    AlertDialog(onDismissRequest = ::dismiss, title = { Text(profile.name) },
        properties = DialogProperties(securePolicy = if (step.action == DtmfAction.PRIVATE && job != null && result == null)
            SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    result != null -> Text(result.orEmpty())
                    job == null -> {
                        Text("${profile.gapMs} ms between tones", style = MaterialTheme.typography.bodySmall)
                        profile.steps.forEachIndexed { index, item ->
                            Column {
                                Text("${index + 1}. ${item.action.title}", style = MaterialTheme.typography.titleSmall)
                                Text(item.detail, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    else -> {
                        Text("Step ${stepIndex + 1} of ${profile.steps.size}", style = MaterialTheme.typography.labelLarge)
                        Text(when (step.action) {
                            DtmfAction.TONES -> "Sending digits"
                            DtmfAction.DELAY -> "Waiting ${step.detail}"
                            DtmfAction.PAUSE -> step.value
                            DtmfAction.PRIVATE -> if (waiting == null) "Sending private digits" else step.value
                        }, style = MaterialTheme.typography.titleMedium)
                        if (waiting != null && step.action == DtmfAction.PRIVATE) {
                            OutlinedTextField(privateDigits, { value ->
                                if (value.length <= 128 && value.all { it in DTMF_KEYS }) privateDigits = value
                            }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Private digits") },
                                supportingText = { Text("Used once for this call.") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                visualTransformation = PasswordVisualTransformation())
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                result != null -> TextButton(onClick = ::dismiss) { Text("Done") }
                job == null -> Button(onClick = ::start) { Text("Start profile") }
                waiting != null && step.action == DtmfAction.PRIVATE ->
                    Button(enabled = validTones(privateDigits), onClick = {
                        waiting.complete(privateDigits)
                        privateDigits = ""
                    }) { Text("Confirm and send") }
                waiting != null -> Button(onClick = { waiting.complete("") }) { Text("Continue") }
            }
        },
        dismissButton = {
            if (result == null) TextButton(onClick = ::dismiss) { Text(if (job == null) "Cancel" else "Stop") }
        })
}
