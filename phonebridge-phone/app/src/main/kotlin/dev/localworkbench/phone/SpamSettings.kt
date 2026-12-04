package dev.localworkbench.phone

import android.Manifest.permission.READ_CONTACTS
import android.content.Intent
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun SpamSettings(a: MainActivity) {
    val spam = a.app.spam
    val revision by spam.revision.collectAsState()
    val options = remember(revision, a.rev) { spam.options() }
    var mode by remember { mutableStateOf(false) }
    var check by remember { mutableStateOf(false) }
    var result by rememberSaveable { mutableStateOf("") }
    RowAction("Spam protection", options.mode) { mode = true }
    val switches = mapOf("blockPrivate" to options.blockPrivate, "blockUnknown" to options.blockUnknown,
        "trustContacts" to options.trustContacts, "allowRepeat" to options.allowRepeat)
    spamFlags.forEach { (key, title) ->
        val checked = switches.getValue(key)
        val enabled = key != "allowRepeat" || options.blockUnknown
        val toggle: (Boolean) -> Unit = { on ->
            if (on && key in listOf("trustContacts", "blockUnknown")) a.allow(READ_CONTACTS) { spam.setOption(key, true) }
            else spam.setOption(key, on)
        }
        Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = toggle)
            .padding(vertical = 6.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp)
                if (key == "allowRepeat") Text("Second call within 15 minutes", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
    }
    if ((options.trustContacts || options.blockUnknown) && !a.granted(READ_CONTACTS))
        RowAction("Grant contacts access", "Contact-based decisions need this permission") { a.allow(READ_CONTACTS) {} }
    RowAction("Number rules", "Allowlist, exact numbers, prefixes and wildcards") { a.page = "Number rules" }
    RowAction("Community lists", "Import, update or remove an offline database") { a.page = "Community lists" }
    RowAction("Check a number", result.ifBlank { "Preview the decision and offline risk score" }) { check = true }
    if (mode) Options("Spam protection", spamModes.map { it to { spam.setOption("spamMode", it) } }) { mode = false }
    if (check) Prompt("Check a number", label = "Phone number", onClose = { check = false }) { raw ->
        a.job {
            val decision = spam.assess(raw).description()
            a.runOnUiThread { result = decision }
            decision
        }
    }
}

@Composable internal fun SpamLists(a: MainActivity, page: String) {
    val spam = a.app.spam
    val revision by spam.revision.collectAsState()
    var rules by remember { mutableStateOf(emptyList<SpamRule>()) }
    var sources by remember { mutableStateOf(emptyList<SpamSource>()) }
    var kind by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var visible by rememberSaveable { mutableIntStateOf(30) }
    LaunchedEffect(page, revision) { withContext(Dispatchers.IO) { spam.directory.rules() to spam.directory.sources() }.let {
        rules = it.first; sources = it.second
    } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == android.app.Activity.RESULT_OK && uri != null) a.job {
            val number = a.contentResolver.query(uri, arrayOf(Phone.NUMBER), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: error("No phone number selected")
            spam.changeRule("allow", number, true)
            "Contact number allowed"
        }
    }
    if (page == "Number rules") {
        RowAction("Allow a contact", "Choose a phone number from Contacts", icon = R.drawable.i_person) {
            runCatching { pick.launch(Intent(Intent.ACTION_PICK, Phone.CONTENT_URI)) }.onFailure { a.notice = "Contacts picker unavailable" }
        }
        ruleTitles.forEach { (key, title) ->
            RowAction(title, when (key) {
                "prefix" -> "Match the beginning of a number, e.g. +1202"
                "wildcard" -> "* matches any digits and ? matches one, e.g. +1202???01*"
                else -> ""
            }, icon = R.drawable.i_plus) { kind = key }
        }
        Section("Personal rules · ${rules.size}")
        rules.take(visible).forEach { rule -> RowAction(rule.value, ruleTitles.getValue(rule.kind)) {
            confirm = "Remove ${rule.value}?" to { a.job { spam.changeRule(rule.kind, rule.value, false); "Rule removed" } }
        } }
        if (rules.size > visible) RowAction("Show more rules") { visible += 30 }
        if (kind.isNotEmpty()) Prompt(ruleTitles.getValue(kind), label = if (kind == "wildcard") "Number pattern" else "Number or prefix",
            onClose = { kind = "" }) { raw -> val selected = kind; a.job { spam.changeRule(selected, raw, true); "Rule saved" } }
    } else {
        RowAction("Import community list", "TXT with one number per line, CSV with number, name, risk, or JSON. Up to 8 MiB.", icon = R.drawable.i_plus) {
            a.choose(arrayOf("*/*")) { uri -> a.job {
                val name = a.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "Community list"
                val count = a.contentResolver.openInputStream(uri)?.use { spam.import(name, it) } ?: error("Cannot open list")
                "Imported $count numbers from $name"
            } }
        }
        Text("Import a new copy with the same filename to replace that list. Personal rules take priority.",
            Modifier.padding(6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Section("Installed lists · ${sources.size}")
        sources.forEach { source -> RowAction(source.name, "${source.count} numbers · Remove list") {
            confirm = "Remove ${source.name}?" to { a.job { spam.removeSource(source.name); "List removed" } }
        } }
    }
    confirm?.let { (message, action) -> Confirm("Remove", message, { confirm = null }, action) }
}
