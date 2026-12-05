package dev.localworkbench.phone

import androidx.core.net.toUri

import android.Manifest.permission.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

class SmsActivity : ComponentActivity() {
    private val app get() = application as PhoneApp
    private val notebook by lazy { SmsNotebook(this) }
    private var draft by mutableStateOf(SmsDraft())
    private var message by mutableStateOf("")
    private var permTick by mutableIntStateOf(0)
    private var sending by mutableStateOf(false)
    private var review by mutableStateOf(false)
    private var needsSmsReview = false
    private val access = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permTick++
        if (it && needsSmsReview) review = true
        needsSmsReview = false
        if (!it) message = "Permission is off. You can continue in your messaging app."
    }
    private val pick = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.let { uri -> runCatching {
            val number = contentResolver.query(uri,arrayOf(Phone.NUMBER),null,null,null)?.use { c -> if (c.moveToFirst()) c.str(0) else "" }.orEmpty()
            val all = smsRecipients(listOf(draft.recipients,number).filter(String::isNotBlank).joinToString(", "))
                ?: error("Check the existing recipients first")
            update(draft.copy(recipients=all.joinToString(", ")))
        }.onFailure { message = "Could not add that number" } }
    }
    private fun update(next: SmsDraft) { draft = next; notebook.save(next); message = "" }
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved); enableEdgeToEdge()
        val external = intent.getStringExtra("draftId").orEmpty().takeIf { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }
        val seed = intent.getStringExtra("recipients").orEmpty().take(1000)
        val previous = saved?.getString("id")?.let(notebook::get)
        draft = previous ?: when {
            external != null -> notebook.get(external) ?: SmsDraft(external,seed,intent.getStringExtra("body").orEmpty().take(MAX_SMS_BODY))
            seed.isNotBlank() -> notebook.list().firstOrNull { it.recipients == seed && app.smsLedger.progress(it.id).total == 0 } ?: SmsDraft(recipients=seed)
            else -> notebook.last() ?: SmsDraft()
        }
        notebook.save(draft)
        setContent { PhoneTheme { Content() } }
    }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("id",draft.id) }
    private fun externalCompose(numbers: List<String>) {
        val i = Intent(Intent.ACTION_SENDTO,("smsto:" + numbers.joinToString(";")).toUri())
            .putExtra("sms_body",draft.body)
        runCatching { startActivity(i) }.onFailure { message = "No messaging app is available" }
    }

    @Composable private fun Content() {
        val revision by app.smsLedger.revision.collectAsState()
        val progress by key(draft.id) { produceState<SmsProgress?>(null,draft.id,revision) {
            value = withContext(Dispatchers.IO) { app.smsLedger.progress(draft.id) }
        } }
        val editable = progress?.total == 0 && !sending
        val numbers = remember(draft.recipients) { smsRecipients(draft.recipients) }
        val length = remember(draft.body) { SmsMessage.calculateLength(draft.body,false) }
        val sims = remember(permTick) {
            if (checkSelfPermission(READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) emptyList() else try {
                getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty()
                    .map { it.subscriptionId to it.displayName.toString() }
            } catch (_: SecurityException) { emptyList() }
        }
        val defaultSim = SubscriptionManager.getDefaultSmsSubscriptionId()
        val selected = draft.sim.takeIf { wanted -> sims.any { it.first == wanted } } ?:
            defaultSim.takeIf(SubscriptionManager::isValidSubscriptionId) ?: sims.singleOrNull()?.first ?: -1
        val simLabel = sims.find { it.first == selected }?.second ?: "default SMS SIM"
        var showDrafts by remember { mutableStateOf(false) }
        var confirmRemove by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal=16.dp,vertical=8.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    IconAction(R.drawable.i_back,"Back"){ finish() }
                    Text("Compose SMS",Modifier.weight(1f),fontSize=25.sp,fontWeight=FontWeight.Bold)
                    TextButton(onClick={showDrafts=true},enabled=!sending){Text("Drafts")}
                    TextButton(onClick={update(SmsDraft())},enabled=!sending){Text("New")}
                }
                OutlinedTextField(draft.recipients,{update(draft.copy(recipients=it.take(1000)))},Modifier.fillMaxWidth(),
                    enabled=editable,label={Text("Recipients")},supportingText={Text("Separate phone numbers with commas")},maxLines=3)
                TextButton(onClick={ runCatching { pick.launch(Intent(Intent.ACTION_PICK,Phone.CONTENT_URI)) }
                    .onFailure { message="No contact picker is available" } },enabled=editable){Text("Add from contacts")}
                OutlinedTextField(draft.body,{update(draft.copy(body=it.take(MAX_SMS_BODY)))},Modifier.fillMaxWidth(),
                    enabled=editable,label={Text("Message")},minLines=4,maxLines=12)
                Text("${if (draft.body.isEmpty()) 0 else length[0]} SMS parts per recipient · ${length[2]} characters left in this part",
                    style=MaterialTheme.typography.bodySmall)
                if (editable && sims.size > 1) {
                    Text("Sending SIM")
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        sims.forEach { (id,label) -> FilterChip(id==selected,{update(draft.copy(sim=id))},{Text(label)}) }
                    }
                } else if (editable && !granted(READ_PHONE_STATE)) {
                    TextButton(onClick={ access.launch(READ_PHONE_STATE) }) { Text("Choose sending SIM") }
                }
                if (progress?.total ?: 0 > 0) Text(progress!!.label(),color=MaterialTheme.colorScheme.primary)
                if (message.isNotEmpty()) Text(message)
                if (editable || sending) {
                    Button(enabled=editable && numbers!=null && draft.body.isNotBlank() &&
                        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING),
                        onClick={
                            if (selected < 0) message="Choose a default SMS SIM or open your messaging app."
                            else if (!granted(SEND_SMS)) { needsSmsReview = true; access.launch(SEND_SMS) }
                            else review=true
                        }) { Text(if (sending) "Submitting…" else "Review SMS") }
                    TextButton(enabled=editable && numbers!=null,onClick={ externalCompose(numbers.orEmpty()) }) { Text("Open in messaging app") }
                }
                TextButton(enabled=!sending && (progress?.pending == 0 || (progress?.since ?: Long.MAX_VALUE) < System.currentTimeMillis()-600000),
                    onClick={confirmRemove=true}) { Text("Remove from drafts") }
            }
        }
        if (review && numbers!=null) AlertDialog(onDismissRequest={review=false},title={Text("Send SMS?")},
            text={Text("${numbers.joinToString(", ")}\n$simLabel · ${length[0]} parts per recipient. Each recipient gets an individual SMS.")},
            dismissButton={TextButton(onClick={review=false}){Text("Cancel")}},
            confirmButton={TextButton(onClick={
                review=false; sending=true
                val snapshot=draft
                scope.launch {
                    try { withContext(Dispatchers.IO) { sendSms(app,snapshot,selected) } }
                    catch (e: Exception) { message=e.localizedMessage ?: "Could not submit SMS" }
                    finally { sending=false }
                }
            }){Text("Send SMS")}})
        if(showDrafts) Options("Saved messages",notebook.list().filter { it.body.isNotBlank() || it.recipients.isNotBlank() }.map { saved ->
            (saved.recipients.ifBlank {"No recipient"} + " · " + saved.body.take(42)) to { update(saved) }
        }) { showDrafts=false }
        if(confirmRemove) Confirm("Remove saved message","Remove this message from PhoneBridge?",{confirmRemove=false}){
            confirmRemove=false; app.smsLedger.forget(draft.id); notebook.remove(draft.id); update(SmsDraft())
        }
    }
}
