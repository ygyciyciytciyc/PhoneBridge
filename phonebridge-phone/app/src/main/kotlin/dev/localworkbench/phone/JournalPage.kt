package dev.localworkbench.phone

import android.Manifest.permission.READ_CALL_LOG
import android.provider.CallLog.Calls
import android.telecom.TelecomManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

internal fun callStamp(at: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))

@Composable
internal fun JournalPage(a: MainActivity) {
    val book = a.app.book
    val journal = book.journal
    val selected = a.journalNumber
    var section by rememberSaveable { mutableStateOf("Notes") }
    var search by rememberSaveable { mutableStateOf("") }
    var notes by remember(selected) { mutableStateOf(emptyList<JournalNote>()) }
    var calls by remember(selected) { mutableStateOf(emptyList<Recent>()) }
    var queue by remember { mutableStateOf(emptyList<List<Recent>>()) }
    var editing by remember(selected) { mutableStateOf<JournalNote?>(null) }
    var error by remember { mutableStateOf("") }
    var loaded by remember(selected, section, search) { mutableStateOf(false) }
    val rev = a.rev
    LaunchedEffect(selected, search, section, rev) {
        error = ""
        try {
            withContext(Dispatchers.IO) {
                if (selected.isNotEmpty()) {
                    val numbers = book.relatedNumbers(selected)
                    val keys = numbers.map(journal::numberKeyFor).toSet()
                    val rows = book.history().filter { it.presentation == TelecomManager.PRESENTATION_ALLOWED && journal.numberKeyFor(it.number) in keys }
                    val entries = journal.search(numbers = numbers)
                    withContext(Dispatchers.Main) { calls = rows; notes = entries }
                } else if (section == "Notes") {
                    val entries = journal.search(search)
                    withContext(Dispatchers.Main) { notes = entries }
                } else {
                    val rows = journal.missed(book.history())
                    withContext(Dispatchers.Main) { queue = rows }
                }
            }
        } catch (e: android.database.SQLException) { error = "The journal could not be opened" }
        catch (e: SecurityException) { error = "Phone access changed. Reopen the journal." }
        loaded = true
    }
    fun edit(number: String, name: String, callKey: String) {
        val key = journal.numberKeyFor(number)
        editing = notes.firstOrNull { it.number == key && it.callKey == callKey }
            ?: JournalNote(number,callKey,name,"","",0)
    }
    if (selected.isEmpty()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (tab in listOf("Notes", "Missed queue")) FilterChip(section == tab, { section = tab }, { Text(tab) })
        }
        if (section == "Notes") {
            SearchBox(search, { search = it }, "Search names, numbers, notes or tags")
            TextButton(onClick = { editing = JournalNote("","","","","",0) }) { Text("Add contact note") }
        } else if (!a.granted(READ_CALL_LOG)) AccessCard("Show missed calls", "Use Android call history to build the callback queue.") { a.allow(READ_CALL_LOG) }
    }
    if (error.isNotEmpty()) Text(error)
    else if (!loaded) LinearProgressIndicator(Modifier.fillMaxWidth())
    else LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
        if (selected.isNotEmpty()) {
            item {
                Section(a.journalName.ifBlank { selected })
                Text(selected)
                if (a.granted(READ_CALL_LOG)) {
                    val answered = calls.count { it.kind == Calls.INCOMING_TYPE }
                    val outgoing = calls.count { it.kind == Calls.OUTGOING_TYPE }
                    val missed = calls.count { it.kind == Calls.MISSED_TYPE }
                    Text("${calls.size} calls · ${elapsedLabel(calls.sumOf { it.duration })} total")
                    Text("$answered incoming · $outgoing outgoing · $missed missed")
                } else AccessCard("Show contact statistics", "Allow call history to include calls on all saved numbers.") { a.allow(READ_CALL_LOG) }
                TextButton(onClick = { edit(selected,a.journalName,"") }) { Text("Edit contact note") }
            }
        }
        if (section == "Notes" || selected.isNotEmpty()) {
            if (notes.isEmpty() && selected.isEmpty()) item { EmptyLabel(if (search.isBlank()) "No saved notes yet" else "No matching notes or tags") }
            items(notes, key = { it.number + ":" + it.callKey }) { note ->
                ListItem(headlineContent = { Text(note.name.ifBlank { note.number }) },
                    supportingContent = { Column {
                        if (note.body.isNotEmpty()) Text(note.body, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        if (note.tags.isNotEmpty()) Text(note.tags, color = MaterialTheme.colorScheme.primary)
                        Text(if (note.callKey.isEmpty()) "Contact note" else "Call note · " + callStamp(org.json.JSONArray(note.callKey).getLong(1)))
                    } }, trailingContent = { TextButton(onClick = { editing = note }) { Text("Edit") } })
            }
        }
        if (selected.isNotEmpty()) {
            items(calls, key = { it.id }) { call ->
                RowAction(kindLabel(call.kind) + " · " + callStamp(call.date), elapsedLabel(call.duration) + " · Note and tags") {
                    edit(call.number,call.name,journal.callKey(call))
                }
            }
        } else if (section == "Missed queue" && a.granted(READ_CALL_LOG)) {
            if (queue.isEmpty()) item { EmptyLabel("No missed calls waiting for follow-up") }
            items(queue, key = { it.first().id }) { group ->
                val call = group.first()
                val visible = call.presentation == TelecomManager.PRESENTATION_ALLOWED && call.number.isNotBlank()
                ListItem(headlineContent = { Text(if (visible) call.caller else "Private caller") },
                    supportingContent = { Text("${group.size} missed · ${callStamp(call.date)}") })
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    if (visible) {
                        TextButton(onClick = { a.call(call.number) }) { Text("Call back") }
                        TextButton(onClick = { a.openJournal(call.number,call.name) }) { Text("Contact journal") }
                    }
                    TextButton(onClick = { a.job { journal.markHandled(group); "Marked handled" } }) { Text("Mark handled") }
                }
                HorizontalDivider()
            }
        }
    }
    editing?.let { note -> key(note) { NoteEditor(note,journal,{ editing = null }) {
        a.rev++; editing = null; a.notice = "Journal updated"
    } } }
}

@Composable
private fun NoteEditor(note: JournalNote, journal: CallJournal, close: () -> Unit, saved: () -> Unit) {
    var number by rememberSaveable { mutableStateOf(note.number) }
    var name by rememberSaveable { mutableStateOf(note.name) }
    var body by rememberSaveable { mutableStateOf(note.body) }
    var tags by rememberSaveable { mutableStateOf(note.tags) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var conflict by remember { mutableStateOf<JournalNote?>(null) }
    val scope = rememberCoroutineScope()
    var loadedVersion by rememberSaveable(number) { mutableLongStateOf(0L) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun commit(updated: JournalNote, expected: Long) {
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { journal.edit(updated,expected) }
                saved()
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                error = failure.localizedMessage ?: "Could not save the note"
            } finally { saving = false }
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text(if (note.callKey.isEmpty()) "Contact note" else "Call note") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (note.number.isEmpty()) {
                OutlinedTextField(number,{ number = it.take(40); conflict = null },label = { Text("Phone number") },singleLine = true)
                OutlinedTextField(name,{ name = it.take(256) },label = { Text("Contact name (optional)") },singleLine = true)
            } else Text(note.name.ifBlank { note.number })
            OutlinedTextField(body,{ body = it.take(8000) },label = { Text("Conversation notes") },minLines = 2,maxLines = 6)
            OutlinedTextField(tags,{ tags = it.take(512) },label = { Text("Tags, separated by commas") })
            if (error.isNotEmpty()) Text(error)
            if (conflict != null) Text("A note already exists for this number. Open it to edit.")
            if (note.updated != 0L) TextButton(onClick = { confirmDelete = true }) { Text("Delete note and tags") }
        } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } }, confirmButton = {
            TextButton(enabled = !saving && journal.numberKeyFor(number).isNotEmpty() && (body.isNotBlank() || tags.isNotBlank()), onClick = {
                val existing = conflict
                if (existing != null) { loadedVersion = existing.updated; name = existing.name; body = existing.body; tags = existing.tags; conflict = null }
                else {
                    saving = true
                    scope.launch {
                        val updated = note.copy(number = number, name = name, body = body, tags = tags, updated = System.currentTimeMillis())
                        // Opening "Add" must never silently replace an existing conversation.
                        val found = if (note.number.isEmpty()) withContext(Dispatchers.IO) {
                            journal.search(numbers = listOf(number)).firstOrNull { it.callKey.isEmpty() }
                        } else null
                        if (found != null && found.updated != loadedVersion) { conflict = found; saving = false }
                        else commit(updated, if (note.number.isEmpty()) loadedVersion else note.updated)
                    }
                }
            }) { Text(if (conflict == null) "Save" else "Open existing") }
        })
    if (confirmDelete) Confirm("Delete note", "Remove this note and its tags?", { confirmDelete = false }) {
        confirmDelete = false; commit(note.copy(body = "", tags = ""),note.updated)
    }
}
