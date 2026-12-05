package dev.localworkbench.phone

import androidx.core.content.edit

import android.Manifest.permission.*
import android.app.role.RoleManager
import android.content.*
import android.content.pm.PackageManager
import android.media.*
import android.net.Uri
import android.os.Bundle
import android.provider.*
import android.telecom.*
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.*

class MainActivity:ComponentActivity(){
    val app get()=application as PhoneApp
    var page by mutableStateOf("Keypad")
    var dialEntry by mutableStateOf(TextFieldValue())
        private set
    var numberEditorFocused = false
        private set
    private var redial = false
    private var dialRevision = 0
    private var lastResumeDialAt = -1L
    var dial: String
        get() = dialEntry.text
        set(value) { dialRevision++; redial = false; dialEntry = TextFieldValue(value, TextRange(value.length)) }

    fun focusNumberEditor(focused: Boolean) {
        numberEditorFocused = focused
        if (focused && redial) {
            dialRevision++
            dialEntry = dialEntry.copy(selection = TextRange(0, dial.length))
        }
    }

    fun editNumber(value: TextFieldValue) {
        if (value.text != dial) {
            if (redial) {
                // A keyboard can move the selection after focus. The first edit still replaces the offered redial.
                val selection = dialEntry.selection
                val before = dial.take(selection.min)
                val after = dial.drop(selection.max)
                if (value.text.length >= before.length + after.length && value.text.startsWith(before) && value.text.endsWith(after)) {
                    dial = dialString(value.text.substring(before.length, value.text.length - after.length))
                    return
                }
                if (selection.collapsed && value.text.length < dial.length && value.text == dial.removeRange(
                    value.selection.min.coerceAtMost(dial.length),
                    (value.selection.min + dial.length - value.text.length).coerceAtMost(dial.length)
                )) { dial = ""; return }
            }
            redial = false
            dialRevision++
        }
        val clean = dialString(value.text)
        fun offset(index: Int) = dialString(value.text.take(index)).length
        dialEntry = if (clean == value.text) value else TextFieldValue(
            clean, TextRange(offset(value.selection.start), offset(value.selection.end))
        )
    }

    fun appendDigits(value: String) {
        if (value.isEmpty()) return
        if (redial) { dial = dialString(value); return }
        val selection = if (numberEditorFocused) dialEntry.selection else TextRange(dial.length)
        val text = dial.replaceRange(selection.min, selection.max, value)
        editNumber(TextFieldValue(text, TextRange(selection.min + value.length)))
    }

    fun deleteDigit() {
        if (redial) { dial = ""; return }
        val selection = if (numberEditorFocused) dialEntry.selection else TextRange(dial.length)
        val start = if (selection.collapsed) (selection.start - 1).coerceAtLeast(0) else selection.min
        editNumber(TextFieldValue(dial.removeRange(start, selection.max), TextRange(start)))
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (page == "Keypad" && !numberEditorFocused && !event.isCtrlPressed && !event.isAltPressed && currentFocus !is android.widget.EditText) {
            val digit = event.unicodeChar.toChar()
            if (digit in "0123456789+*#") { appendDigits(digit.toString()); return true }
            if (keyCode == KeyEvent.KEYCODE_DEL) { deleteDigit(); return true }
        }
        return super.onKeyDown(keyCode,event)
    }
    private fun showLastOutgoing() {
        val revision = ++dialRevision
        fun offer(number: String) {
            dialEntry = TextFieldValue(number, if (numberEditorFocused) TextRange(0, number.length) else TextRange(number.length))
        }
        offer(app.book.prefs.getString("lastDial", "").orEmpty())
        redial = true
        app.main.launch {
            val last = withContext(Dispatchers.IO) { app.book.lastOutgoing() }
            if (!isDestroyed && revision == dialRevision && redial) offer(last)
        }
    }
    var rev by mutableIntStateOf(0)
    var notice by mutableStateOf("")
    var pending by mutableStateOf<Pair<String,Boolean>?>(null)
    var preparedLine:Line?=null
    var carrierResponse by mutableStateOf("")
    var historyNumber by mutableStateOf("")
    var journalNumber by mutableStateOf("")
    var journalName by mutableStateOf("")
    var journalParent by mutableStateOf("Recents")
    fun openJournal(number: String = "", name: String = "") {
        if (page != "Call journal") journalParent = page
        journalNumber = number; journalName = name; page = "Call journal"
    }
    private var onPermission:(()->Unit)?=null
    private var onFile:((Uri)->Unit)?=null
    private var ringKey=""
    private val request=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){
        rev++;val callback=onPermission;onPermission=null;if(it.values.all{v->v})callback?.invoke() else notice="Permission is off. You can enable it in Settings."
    }
    private val roleRequest=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){rev++}
    private val file=registerForActivityResult(ActivityResultContracts.OpenDocument()){u->val callback=onFile;onFile=null;if(u!=null){
        runCatching {contentResolver.takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION)};callback?.invoke(u)
    }}
    private val save=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")){u->if(u!=null)job{"Saved ${app.book.exportHistory(u)} call entries"}}
    private val csv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) job { "Exported notes and ${app.book.exportCsv(uri)} calls" }
    }
    fun saveCsv() = csv.launch("phone-call-journal.csv")
    private val tonePicker=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){r->
        if(r.resultCode==RESULT_OK){val u=r.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI,Uri::class.java)
            app.book.prefs.edit { putString(ringKey,u?.toString()) };rev++}
    }
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);enableEdgeToEdge()
        if (savedInstanceState == null) route(intent) else {
            page = savedInstanceState.getString("page", page).takeIf { saved ->
                saved in settingsSections || tabs.any { it.first == saved } || saved in listOf("Settings", "Call screen style", "Number rules", "Community lists", "Call journal")
            } ?: "Keypad"
            journalNumber = savedInstanceState.getString("journalNumber").orEmpty()
            journalName = savedInstanceState.getString("journalName").orEmpty()
            journalParent = savedInstanceState.getString("journalParent", "Recents")
            dial = savedInstanceState.getString("dial", dial)
            dialEntry = dialEntry.copy(selection = TextRange(
                savedInstanceState.getInt("dialStart", dial.length).coerceIn(0, dial.length),
                savedInstanceState.getInt("dialEnd", dial.length).coerceIn(0, dial.length)
            ))
            redial = savedInstanceState.getBoolean("redial")
            if (redial) showLastOutgoing()
        }
        setContent { PhoneTheme { DialerSurface(this) { style -> Home(this, style) } } }
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);route(intent)}
    override fun onResume(){
        super.onResume(); rev++
        val stamp=app.book.prefs.getLong("lastDialAt",0)
        if(page=="Keypad" && intent?.data?.scheme!="tel" &&
            (redial || (lastResumeDialAt>=0 && stamp>lastResumeDialAt))) showLastOutgoing()
        lastResumeDialAt=stamp
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("journalNumber", journalNumber)
        outState.putString("journalName", journalName)
        outState.putString("journalParent", journalParent)
        outState.putString("page", page)
        outState.putString("dial", dial)
        outState.putBoolean("redial", redial)
        outState.putInt("dialStart", dialEntry.selection.start)
        outState.putInt("dialEnd", dialEntry.selection.end)
    }
    private fun route(i:Intent){
        when{ i.action == Intent.ACTION_MAIN && app.calls.current() != null -> app.calls.service?.onBringToForeground(false)
            i.data?.scheme=="tel"->{dial=dialString(i.data?.schemeSpecificPart.orEmpty());page="Keypad"}
            i.action?.startsWith("dev.localworkbench.phone.")==true->{page=when(i.action?.substringAfterLast('.')){"recents"->"Recents";"contacts"->"Contacts";"favorites"->"Favorites";"voicemail"->"Voicemail";else->"Keypad"};if(page=="Keypad")showLastOutgoing()}
            else -> {page="Keypad";showLastOutgoing()}
        }
    }
    fun role(which:String=RoleManager.ROLE_DIALER){
        val m=getSystemService(RoleManager::class.java)
        if(m.isRoleAvailable(which) && !m.isRoleHeld(which))roleRequest.launch(m.createRequestRoleIntent(which)) else notice=if(m.isRoleHeld(which))"Already enabled" else "Role unavailable on this device"
    }
    fun allow(vararg perms:String,after:()->Unit={}){
        val missing=perms.filterNot(::granted)
        if(missing.isEmpty())after() else {onPermission=after;request.launch(missing.toTypedArray())}
    }
    fun open(i:Intent){runCatching{startActivity(i)}.onFailure{notice="No installed app handles this action"}}
    fun system(vararg intents:Intent){
        for(i in intents){if(runCatching{startActivity(i)}.isSuccess)return}
        notice="This firmware does not expose that setting"
    }
    fun job(block:()->String){app.main.launch {notice=runCatching { withContext(Dispatchers.IO){block()} }.getOrElse{"Could not complete the action: "+(it.localizedMessage?:"access unavailable").take(110)};rev++}}
    fun choose(types:Array<String>,callback:(Uri)->Unit){onFile=callback;file.launch(types)}
    fun saveHistory()=save.launch("phone-call-history.json")
    fun ringtone(key:String){ringKey=key;tonePicker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE,RingtoneManager.TYPE_RINGTONE).putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT,false)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,app.book.prefs.getString(key,null)?.let(Uri::parse)?:Settings.System.DEFAULT_RINGTONE_URI))}
    fun copy(s:String){getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Phone number",s));notice="Copied"}
    fun paste(){val s=getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty();appendDigits(dialString(s))}
    fun sms(n:String)=open(Intent(this,SmsActivity::class.java).putExtra("recipients",n))
    fun externalVideo(contact:Long){
        app.main.launch {
            val actions=withContext(Dispatchers.IO){
                runCatching {contentResolver.query(ContactsContract.Data.CONTENT_URI,arrayOf(ContactsContract.Data._ID, ContactsContract.Data.MIMETYPE),
                    ContactsContract.Data.CONTACT_ID+" = ? AND "+ContactsContract.Data.MIMETYPE+" LIKE ?",arrayOf(contact.toString(),"%video%"),null)?.use{c->
                    buildList{while(c.moveToNext()){
                        val mime=c.getString(1)
                        if(mime.contains("call",true) || mime.contains("chat",true)){
                            val intent=Intent(Intent.ACTION_VIEW).setDataAndType(ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI,c.getLong(0)),mime)
                            if(intent.resolveActivity(packageManager)!=null)add(intent)
                        }
                    }}
                }.orEmpty()}.getOrDefault(emptyList())
            }
            if(actions.isEmpty())notice="No installed video calling app has registered an action for this contact"
            else open(Intent.createChooser(actions.first(),"Video call").apply{putExtra(Intent.EXTRA_INITIAL_INTENTS,actions.drop(1).toTypedArray())})
        }
    }
    fun addContact(n:String)=open(Intent(Intent.ACTION_INSERT,ContactsContract.Contacts.CONTENT_URI).putExtra(ContactsContract.Intents.Insert.PHONE,n))
    fun call(n:String,video:Boolean=false){
        val clean=dialString(n);if(clean.isEmpty()){showLastOutgoing();return}
        if(app.emergency(clean)){runCatching{app.place(clean,false,null)}.onFailure{open(Intent(Intent.ACTION_DIAL,Uri.fromParts("tel",clean,null)).setPackage(getSystemService(TelecomManager::class.java).systemDialerPackage))};return}
        if(!app.role()){notice="Choose PhoneBridge Phone as the default phone app to place calls";role();return}
        allow(CALL_PHONE,READ_PHONE_STATE){
            val list=lines();val prepared=preparedLine;preparedLine=null
            if(prepared!=null && list.any{it.key==prepared.key}){place(clean,video,prepared);return@allow}
            val pref=app.book.prefs.getString("sim","System default")
            val chosen=list.find{it.key==pref}
            if(list.size>1 && (pref=="Always ask" || (pref!="System default" && chosen==null)))pending=clean to video
            else place(clean,video,chosen)
        }
    }
    fun place(n:String,video:Boolean,line:Line?){
        pending=null
        runCatching{check(app.place(n,video,line))}.onFailure{notice="Call could not start: "+(it.localizedMessage?:"Telecom unavailable").take(90)}
    }
    fun voicemail(line:Line?=null){
        val ls=lines();val tm=getSystemService(TelecomManager::class.java)
        val h=line?.handle?:(try { tm.getDefaultOutgoingPhoneAccount("tel") } catch (_:SecurityException) { null })?:ls.singleOrNull()?.handle
        val n=app.book.prefs.getString("vm/"+h?.id,null)?:try {tm.getVoiceMailNumber(h)} catch (_:SecurityException) {null}
        if(n.isNullOrBlank()){page="Voicemail";notice="Choose a voicemail number or open carrier voicemail settings"}else if(line!=null)place(n,false,line)else call(n)
    }
    fun keyTone(ch:Char){
        if(!app.book.prefs.getBoolean("keyTone",false) || getSystemService(AudioManager::class.java).ringerMode!=AudioManager.RINGER_MODE_NORMAL)return
        val t=if(ch=='*')ToneGenerator.TONE_DTMF_S else if(ch=='#')ToneGenerator.TONE_DTMF_P else ch.digitToInt()
        runCatching{val g=ToneGenerator(AudioManager.STREAM_DTMF,30);g.startTone(t,80);android.os.Handler(mainLooper).postDelayed({g.release()},140)}
    }
}
