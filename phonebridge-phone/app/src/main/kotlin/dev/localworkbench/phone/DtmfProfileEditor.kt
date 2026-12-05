package dev.localworkbench.phone

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun DtmfProfileList(store: DtmfProfileStore, choose: ((DtmfProfile) -> Unit)? = null) {
    var draft by remember { mutableStateOf<DtmfProfile?>(null) }
    Column {
        if (store.profiles.isNotEmpty()) {
            Section("Saved profiles")
            store.profiles.forEach { profile ->
                RowAction(profile.name, stepCount(profile)) {
                    if (choose == null) draft = profile else choose(profile)
                }
            }
        }
        RowAction("New profile", "Build a sequence from scratch", R.drawable.i_plus) { draft = DtmfProfile() }
        Section("Start from a template")
        for (template in DtmfTemplate.entries) {
            val detail = when (template) {
                DtmfTemplate.MENU -> "Wait for a menu, then choose two options"
                DtmfTemplate.VOICEMAIL -> "Enter a private PIN, then select a mailbox option"
                DtmfTemplate.CONFERENCE -> "Enter a meeting code when the bridge is ready"
            }
            RowAction(template.title, detail) { draft = template.draft() }
        }
    }
    draft?.let { original ->
        key(original.id) {
            ProfileEditor(original, existing = store.profiles.any { it.id == original.id },
                close = { draft = null }, save = { profile ->
                    store.save(profile)
                    draft = null
                    choose?.invoke(profile)
                }, delete = { store.delete(original.id); draft = null })
        }
    }
}

private fun stepCount(profile: DtmfProfile) =
    if (profile.steps.size == 1) "1 step" else "${profile.steps.size} steps"

private data class StepEdit(val index: Int, val action: DtmfAction)

@Composable
private fun ProfileEditor(original: DtmfProfile, existing: Boolean, close: () -> Unit,
                          save: (DtmfProfile) -> Unit, delete: () -> Unit) {
    var name by remember { mutableStateOf(original.name) }
    var gap by remember { mutableStateOf(original.gapMs.toString()) }
    var steps by remember { mutableStateOf(original.steps) }
    var edit by remember { mutableStateOf<StepEdit?>(null) }
    var adding by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val profile = original.copy(name = name.trim(), gapMs = gap.toIntOrNull() ?: -1, steps = steps)

    AlertDialog(onDismissRequest = close, title = { Text(if (existing) "Edit DTMF profile" else "New DTMF profile") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { if (it.length <= 64) name = it }, Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text("Profile name") })
                OutlinedTextField(gap, { gap = it }, Modifier.fillMaxWidth(), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text("Gap between tones (ms)") }, isError = profile.gapMs !in toneGapRange,
                    supportingText = { Text("50 to 5000 ms of silence after each tone.") })
                Section("Steps")
                steps.forEachIndexed { index, step ->
                    var options by remember { mutableStateOf(false) }
                    fun move(to: Int) {
                        steps = steps.toMutableList().apply { add(to, removeAt(index)) }
                        options = false
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            RowAction("${index + 1}. ${step.action.title}", step.detail) { edit = StepEdit(index, step.action) }
                        }
                        Box {
                            IconAction(R.drawable.dial_more, "Options for step ${index + 1}") { options = true }
                            DropdownMenu(options, { options = false }) {
                                DropdownMenuItem({ Text("Move up") }, { move(index - 1) }, enabled = index > 0)
                                DropdownMenuItem({ Text("Move down") }, { move(index + 1) }, enabled = index < steps.lastIndex)
                                DropdownMenuItem({ Text("Remove step") }, {
                                    options = false
                                    steps = steps.toMutableList().apply { removeAt(index) }
                                })
                            }
                        }
                    }
                    HorizontalDivider()
                }
                if (steps.none { it.action == DtmfAction.TONES || it.action == DtmfAction.PRIVATE })
                    Text("Add digits or a private input to send during the call.", style = MaterialTheme.typography.bodySmall)
                Box {
                    OutlinedButton(onClick = { adding = true }, enabled = steps.size < 64) { Text("Add step") }
                    DropdownMenu(adding, { adding = false }) {
                        DtmfAction.entries.forEach { action ->
                            DropdownMenuItem({ Text(action.title) }, { adding = false; edit = StepEdit(steps.size, action) })
                        }
                    }
                }
                if (existing) TextButton(onClick = { confirmDelete = true }) {
                    Text("Delete profile", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(enabled = profile.valid, onClick = { save(profile) }) { Text("Save profile") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })

    edit?.let { target ->
        val initial = steps.getOrNull(target.index)?.value ?: if (target.action == DtmfAction.DELAY) "2000" else ""
        StepEditor(target.action, initial, close = { edit = null }) { updated ->
            steps = steps.toMutableList().apply { if (target.index == size) add(updated) else set(target.index, updated) }
            edit = null
        }
    }
    if (confirmDelete) Confirm("Delete profile?", original.name, { confirmDelete = false }, delete)
}

@Composable
private fun StepEditor(action: DtmfAction, initial: String, close: () -> Unit, apply: (DtmfStep) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    val step = DtmfStep(action, value.trim())
    val label = when (action) {
        DtmfAction.TONES -> "Digits"
        DtmfAction.DELAY -> "Delay (ms)"
        else -> "Prompt"
    }
    val hint = when (action) {
        DtmfAction.TONES -> "Use 0–9, * or #. For a PIN, add a Private input step."
        DtmfAction.DELAY -> "Wait 1 to 120000 milliseconds before the next step."
        DtmfAction.PAUSE -> "Tell the caller what to listen for before tapping Continue."
        DtmfAction.PRIVATE -> "Name the input, such as Voicemail PIN. Enter and confirm the digits during the call."
    }
    val keyboard = when (action) {
        DtmfAction.TONES -> KeyboardType.Phone
        DtmfAction.DELAY -> KeyboardType.Number
        else -> KeyboardType.Text
    }
    AlertDialog(onDismissRequest = close, title = { Text(action.title) },
        text = { OutlinedTextField(value, { value = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(label) }, supportingText = { Text(hint) },
            keyboardOptions = KeyboardOptions(keyboardType = keyboard)) },
        confirmButton = { TextButton(enabled = step.valid, onClick = { apply(step) }) { Text("Apply step") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
