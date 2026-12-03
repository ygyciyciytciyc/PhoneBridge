package dev.localworkbench.phone

import android.Manifest.permission.*
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.*
import android.media.*
import android.net.Uri
import android.provider.Settings
import android.provider.VoicemailContract.Voicemails
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

val settingsSections=listOf("Speed dial","Dialer appearance","Call appearance","Sounds and alerts","Call controls","Caller ID and blocking","SIM and carrier services","Recordings","Voicemail","Backup and restore")
@Composable fun PreferencesPage(a:MainActivity,page:String, openDialerAppearance: () -> Unit){
    val app=a.app;val p=app.book.prefs;val rev=a.rev
    var prompt by remember(page){mutableStateOf<Triple<String,String,(String)->Unit>?>(null)}
    var opt by remember(page){mutableStateOf<Pair<String,List<Pair<String,()->Unit>>>?>(null)}
    var confirm by remember(page){mutableStateOf<Pair<String,()->Unit>?>(null)}
    val storeString:(String,String)->Unit={k,v->p.edit().putString(k,v).apply();a.rev++}
    fun choices(title:String,key:String,values:List<String>,default:String)= title to values.map{v->(v+if(p.getString(key,default)==v)" · Selected" else "") to {storeString(key,v)}}
    fun text(title:String,key:String,default:String=""){prompt=Triple(title,p.getString(key,default).orEmpty()){v->storeString(key,v)}}
    val lines=remember(rev){a.lines()};var sim by remember(page){mutableStateOf<Line?>(null)}
    val selected=sim?:lines.firstOrNull()
    var networkPanel by remember(page){mutableStateOf("")}
    fun intent(action:String)=Intent(action).apply{
        selected?.let{line->putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE,line.handle)
            (try {a.getSystemService(TelephonyManager::class.java).getSubscriptionId(line.handle)} catch (_:SecurityException) {null})?.let{id->putExtra(Settings.EXTRA_SUB_ID,id);putExtra("android.telephony.extra.SUBSCRIPTION_INDEX",id)}}
    }
    fun carrier(){a.system(intent(TelecomManager.ACTION_SHOW_CALL_SETTINGS),intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),intent(Settings.ACTION_WIRELESS_SETTINGS))}
    val media=remember{MediaPlayer()}
    var playing by remember(page){mutableStateOf("")}
    DisposableEffect(media){onDispose{media.release()}}
    DisposableEffect(page){onDispose{runCatching{media.reset()}}}
    fun play(uri:Uri,title:String){
        runCatching {media.reset();if(playing==title){playing="";return}
            media.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());media.setDataSource(a,uri)
            media.setOnPreparedListener{it.start()};media.setOnCompletionListener{playing=""};media.setOnErrorListener{_,_,_->playing="";a.notice="Audio unavailable";true}
            media.prepareAsync();playing=title
        }.onFailure{a.notice="Audio unavailable";playing=""}
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom=26.dp)){
        when(page){
            "Settings"->{
                AccessCard(if(app.role())"Default phone app" else "Set as default phone app",if(app.role())"PhoneBridge Phone handles calls on this device." else "Use the dial pad and incoming call screen with your SIM."){a.role()}
                settingsSections.forEach{n->RowAction(n){if(n=="Dialer appearance") openDialerAppearance() else a.page=n;if(n=="Recordings")a.historyNumber=""};HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant.copy(.45f))}
            }
            "Speed dial"->{RowAction("1 · Voicemail", "Hold 1 on the keypad"){a.page="Voicemail"}
                (2..9).forEach{n->RowAction("Key $n",p.getString("speed/$n","Unassigned").orEmpty()){prompt=Triple("Speed dial $n",p.getString("speed/$n","").orEmpty()){storeString("speed/$n",dialString(it))}}}}
            "Call appearance"->{
                RowAction("Call screen style", "Appearance and previews for incoming and active calls") { a.page = "Call screen style" }
                RowAction("Theme",p.getString("theme","System").orEmpty()){opt=choices("Theme","theme",listOf("System","Light","Dark"),"System")}
                RowAction("Incoming calls",p.getString("appearance","Full screen").orEmpty()){opt=choices("Incoming calls","appearance",listOf("Full screen","Pop-up","Mini pop-up"),"Full screen")}
                RowAction("Call layout",p.getString("callLayout","Portrait").orEmpty()){opt=choices("Call layout","callLayout",listOf("Portrait","Compact"),"Portrait")}
                PrefSwitch(a,"Floating ongoing call","floating",true,"Minimize to picture-in-picture")
                PrefSwitch(a,"Use video audio as ringtone","backgroundAudio",false) { enabled ->
                    if (enabled && p.getString("videoBackground", null) == null) {
                        val style = DialerStyle.read(p, calls = true)
                        if (style.backdrop == Backdrop.VIDEO) p.edit().putString("videoBackground", style.video).apply()
                    }
                }
                if (p.getBoolean("backgroundAudio", false)) RowAction("Choose ringtone video", icon = R.drawable.dial_video) {
                    a.choose(arrayOf("video/*")) { uri -> p.edit().putString("videoBackground", uri.toString()).apply(); a.rev++ }
                }
                RowAction("Full-screen notification access"){a.system(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,Uri.parse("package:"+a.packageName)))}
            }
            "Sounds and alerts"->{
                RowAction("Ringtone","Default for all lines"){a.ringtone("tone")}
                lines.forEach{line->RowAction("Ringtone · "+line.label){a.ringtone("tone/"+line.handle.id)}}
                val am=a.getSystemService(AudioManager::class.java)
                var volume by remember(rev){mutableFloatStateOf(am.getStreamVolume(AudioManager.STREAM_RING).toFloat())}
                val max=am.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)
                Text("Ringtone volume");Slider(volume,{volume=it},valueRange=0f..max.toFloat(),onValueChangeFinished={runCatching{am.setStreamVolume(AudioManager.STREAM_RING,volume.toInt(),0)}.onFailure{a.notice="Android manages this volume in the current sound mode"}})
                PrefSwitch(a,"Vibrate while ringing","vibrateRing",true)
                RowAction("Vibration pattern",p.getString("vibration","Pulse").orEmpty()){opt=choices("Vibration pattern","vibration",listOf("Pulse","Double"),"Pulse")}
                PrefSwitch(a,"Vibrate when answered","connectVibrate",false);PrefSwitch(a,"Vibrate when call ends","endVibrate",false)
                PrefSwitch(a,"Call connection tone","connectTone",false);PrefSwitch(a,"Call end tone","endTone",false);PrefSwitch(a,"Keypad sounds","keyTone",false)
                PrefSwitch(a,"Read caller name aloud","readName",false)
                RowAction("Missed call alerts and badges"){a.system(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,a.packageName))}
                RowAction("Do Not Disturb exceptions","Choose allowed callers, repeat callers and notification interruptions"){a.system(Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS),Intent("android.settings.ZEN_MODE_SETTINGS"))}
                PrefSwitch(a,"Quiet other notifications during calls","callDnd",false,"Applies your call-specific rule while a call is active"){enabled->if(enabled && !a.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted)a.system(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))}
            }
            "Call controls"->{
                RowAction("Answer gesture",p.getString("answerGesture","Tap").orEmpty()){opt=choices("Answer gesture","answerGesture",listOf("Tap","Swipe"),"Tap")}
                PrefSwitch(a,"Answer with volume up","volumeAnswer",false,"While the incoming call screen is visible")
                RowAction("Power button ends call","Android accessibility setting"){a.system(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))}
                RowAction("Quick decline messages","One message per line"){text("Quick decline messages","replies","I can’t talk right now.\nI’ll call you back.")}
                RowAction("Automatic answer",p.getString("autoAnswer","Off").orEmpty()){opt=choices("Automatic answer","autoAnswer",listOf("Off","Headset or Bluetooth","Speaker"),"Off")}
                RowAction("Automatic answer delay","${p.getInt("autoDelay",5)} seconds"){opt="Answer delay" to listOf(2,5,10,15,30).map{n->"$n seconds" to {p.edit().putInt("autoDelay",n).apply();a.rev++}}}
                PrefSwitch(a,"Swipe to call or text in Recents","swipeHistory",true)
                RowAction("TTY and hearing aid settings"){a.system(intent(TelecomManager.ACTION_SHOW_CALL_ACCESSIBILITY_SETTINGS),Intent("android.settings.HEARING_DEVICES_SETTINGS"),Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))}
                if(FoldControls.supported(a)){
                    Section("Flip phone");PrefSwitch(a,"Open to answer","foldAnswer",false);PrefSwitch(a,"Close to end","foldEnd",false)
                    PrefSwitch(a,"Use earpiece when opened","foldEar",false);PrefSwitch(a,"Use speaker when closed","foldSpeaker",false)
                }
                RowAction("Cover-screen phone widget","Available on launchers that accept Android call widgets"){PhoneWidget.pin(a)}
            }
            "Caller ID and blocking"->{
                RowAction("Caller ID and spam role",if(app.role(RoleManager.ROLE_CALL_SCREENING))"Enabled" else "Choose PhoneBridge Phone"){a.role(RoleManager.ROLE_CALL_SCREENING)}
                PrefSwitch(a,"Block private or withheld numbers","blockPrivate",false)
                RowAction("Spam protection",p.getString("spamMode","Warn").orEmpty()){opt=choices("Spam protection","spamMode",listOf("Warn","Block known spam","Block high risk"),"Warn")}
                Section("Blocked numbers")
                var blocked by remember(rev){mutableStateOf(emptyList<Pair<Long,String>>())}
                LaunchedEffect(rev){blocked=withContext(Dispatchers.IO){runCatching{app.book.blocked()}.getOrDefault(emptyList())}}
                RowAction("Block a number",icon=R.drawable.i_plus){prompt=Triple("Block a number",""){n->a.job{app.book.block(n);"Number blocked"}}}
                blocked.forEach{(id,n)->RowAction(n,"Unblock"){confirm="Unblock $n?" to {a.job{app.book.unblock(id);"Number unblocked"}}}}
                Section("Caller directory")
                Text("Business names and spam labels come from entries you add or import.",color=MaterialTheme.colorScheme.onSurfaceVariant)
                RowAction("Report spam or label a business"){prompt=Triple("Phone number",""){n->if(numberKey(n).isNotBlank())opt="Label $n" to listOf(
                    "Known spam" to {app.book.report(n,"Reported spam",1);a.rev++},"High-risk scam" to {app.book.report(n,"High-risk scam",2);a.rev++},
                    "Business name" to {prompt=Triple("Business name",""){label->app.book.report(n,label,0);a.rev++}})}}
                RowAction("Import caller directory","JSON rows with number, name and risk (0, 1 or 2)"){a.choose(arrayOf("application/json","text/*")){u->a.job{
                    val raw=a.contentResolver.openInputStream(u)!!.use{it.readNBytes(2_000_001)};require(raw.size<=2_000_000)
                    val rows=org.json.JSONArray(String(raw,Charsets.UTF_8));require(rows.length()<=15000)
                    val entries=(0 until rows.length()).map{i->rows.getJSONObject(i).let{j->Triple(j.getString("number"),j.getString("name"),j.getInt("risk"))}};require(entries.all{numberKey(it.first).isNotBlank() && it.third in 0..2})
                    entries.forEach{app.book.report(it.first,it.second,it.third)};"Imported ${entries.size} entries"
                }}}
            }
            "SIM and carrier services"->{
                if(!a.granted(READ_PHONE_STATE))RowAction("Show SIM accounts"){a.allow(READ_PHONE_STATE)}
                RowAction("Default calling SIM",lines.find{it.key==p.getString("sim","")}?.label?:p.getString("sim","System default").orEmpty()){
                    opt="Default calling SIM" to (listOf("System default" to "System default","Always ask" to "Always ask")+lines.map{it.label to it.key}).map{(label,id)->label to {storeString("sim",id)}}
                }
                if(lines.isNotEmpty())RowAction("Carrier settings for",selected?.label.orEmpty()){opt="SIM" to lines.map{line->line.label to {sim=line}}}
                Section("Calling services")
                RowAction("Call forwarding","Always, busy, unanswered or unreachable"){networkPanel="Call forwarding"}
                RowAction("Call waiting"){networkPanel="Call waiting"};RowAction("Call barring","Outgoing, international, incoming and roaming"){networkPanel="Call barring"}
                RowAction("Outgoing caller ID","Network default, show or hide"){networkPanel="Outgoing caller ID"}
                RowAction("Send a USSD request","Run a carrier service code on the selected SIM"){networkPanel="USSD"}
                RowAction("Fixed dialing numbers (PIN2)"){carrier()}
                RowAction("Wi-Fi Calling","Calling preference and registration"){a.system(intent("android.settings.WIFI_CALLING_SETTINGS"),intent(TelecomManager.ACTION_SHOW_CALL_SETTINGS),intent(Settings.ACTION_WIRELESS_SETTINGS))}
                RowAction("Mobile network voice services","VoLTE, VoNR and carrier video availability"){a.system(intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),intent(Settings.ACTION_WIRELESS_SETTINGS))}
                RowAction("Assisted international dialing"){carrier()}
                RowAction("Galaxy Watch, Android Auto and car hands-free","Android Telecom supplies eligible calls to connected endpoints"){a.system(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))}
                RowAction("Samsung calls and texts on other devices"){a.system(Intent("com.samsung.android.mdecservice.CMC_SETTINGS"),Intent(Settings.ACTION_SETTINGS))}
            }
            "Recordings"->{
                val available=app.recording.available
                Text(if(available)"This device permits carrier call recording." else "Samsung reserves cellular call audio on this installation. You can import an existing audio recording.",color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(app.granted("android.permission.CAPTURE_AUDIO_OUTPUT") && !a.granted(RECORD_AUDIO))RowAction("Allow recording"){a.allow(RECORD_AUDIO)}
                RowAction("Record calls automatically",if(available)p.getString("recordMode","Manual").orEmpty() else "Requires system call-audio access",enabled=available){opt=choices("Record calls","recordMode",listOf("Manual","All calls","Unsaved numbers","Selected numbers"),"Manual")}
                if(available && p.getString("recordMode","")=="Selected numbers")RowAction("Selected numbers","One number per line"){text("Numbers to record","recordNumbers")}
                RowAction("Import audio recording",icon=R.drawable.i_plus){a.choose(arrayOf("audio/*")){u->val n=a.historyNumber;a.job{app.recording.importAudio(u,u.lastPathSegment?.substringAfterLast('/')?.take(100)?:"Recording",n);"Recording imported"}}}
                val rows=remember(rev,a.historyNumber){app.recording.list().filter{a.historyNumber.isEmpty() || numberKey(it.number)==numberKey(a.historyNumber)}}
                if(a.historyNumber.isNotEmpty())RowAction("Show all recordings",a.historyNumber){a.historyNumber=""}
                rows.forEach{c->RowAction(c.name,DateFormat.getDateTimeInstance().format(Date(c.at))){opt=c.name to listOf(
                    (if(playing==c.id)"Stop" else "Play") to {play(Uri.fromFile(c.file),c.id)},
                    "Share" to {val u=FileProvider.getUriForFile(a,a.packageName+".files",c.file);a.open(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("audio/*").putExtra(Intent.EXTRA_STREAM,u).apply{clipData=ClipData.newRawUri("Recording",u)}.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"Share recording"))},
                    "Delete" to {confirm="Delete this recording?" to {a.job{app.recording.delete(c);"Recording deleted"}}})}}
            }
            "Voicemail"->{
                val current=selected
                if(lines.size>1)RowAction("Voicemail SIM",current?.label.orEmpty()){opt="SIM" to lines.map{line->line.label to {sim=line}}}
                RowAction("Call voicemail",icon=R.drawable.i_mail){a.voicemail(current)}
                RowAction("Voicemail number",p.getString("vm/"+current?.handle?.id,"Carrier default").orEmpty()){prompt=Triple("Voicemail number",p.getString("vm/"+current?.handle?.id,"").orEmpty()){v->
                    val key="vm/"+current?.handle?.id;val n=dialString(v);if(n.isEmpty())p.edit().remove(key).apply()else storeString(key,n);a.rev++}}
                RowAction("Carrier voicemail settings"){a.system(intent(TelephonyManager.ACTION_CONFIGURE_VOICEMAIL),intent(TelecomManager.ACTION_SHOW_CALL_SETTINGS))}
                Section("Visual voicemail")
                var mail by remember{mutableStateOf(emptyList<MailRow>())};var access by remember{mutableStateOf(false)}
                LaunchedEffect(rev){val result=withContext(Dispatchers.IO){runCatching{app.book.voicemail()}};access=result.isSuccess;mail=result.getOrDefault(emptyList())}
                if(mail.isEmpty())Text(if(access)"No messages in the voicemail provider." else "This carrier or firmware has not granted visual voicemail access.",color=MaterialTheme.colorScheme.onSurfaceVariant)
                mail.forEach{m->RowAction(m.number.ifBlank{"Voicemail"},DateFormat.getDateTimeInstance().format(Date(m.date))+" · "+elapsedLabel(m.duration)){
                    val uri=ContentUris.withAppendedId(Voicemails.CONTENT_URI,m.id)
                    opt="Voicemail" to buildList{if(m.audio)add("Play or stop message" to {play(uri,m.id.toString())});add("Delete" to {confirm="Delete this voicemail?" to {a.job{check(a.contentResolver.delete(uri,null,null)>0);"Voicemail deleted"}}})}
                }}
                Section("Direct Voicemail");Text("Samsung’s local greeting, delayed answer and pickup require its privileged answering service. Decline to voicemail uses your carrier mailbox.",color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            "Backup and restore"->{
                RowAction("Export call history","Choose where to save your JSON backup"){a.allow(READ_CALL_LOG){a.saveHistory()}}
                RowAction("Restore call history","Import missing entries from a PhoneBridge Phone backup"){a.choose(arrayOf("application/json","text/*")){u->confirm="Add missing calls from this backup?" to {a.allow(READ_CALL_LOG,WRITE_CALL_LOG){a.job{"Restored ${app.book.restoreHistory(u)} entries"}}}}}
                RowAction("Samsung Smart Switch","Open the installed transfer app"){val i=a.packageManager.getLaunchIntentForPackage("com.sec.android.easyMover");if(i!=null)a.open(i)else a.notice="Smart Switch is unavailable"}
            }
        }
    }
    if(networkPanel.isNotEmpty()) CarrierCodes(a,networkPanel,selected,{carrier()}){networkPanel=""}
    prompt?.let{(title,value,done)->Prompt(title,value,onClose={prompt=null},onSave=done)}
    opt?.let{(title,items)->Options(title,items){opt=null}}
    confirm?.let{(title,yes)->Confirm("Confirm change",title,{confirm=null},yes)}
}
@Composable fun PrefSwitch(a:MainActivity,title:String,key:String,default:Boolean,summary:String="",changed:(Boolean)->Unit={}){
    val rev=a.rev;val p=a.app.book.prefs
    Row(Modifier.fillMaxWidth().padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text(title,fontSize=16.sp);if(summary.isNotEmpty())Text(summary,fontSize=12.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        Switch(checked=p.getBoolean(key,default),onCheckedChange={v->p.edit().putBoolean(key,v).apply();changed(v);a.rev++})}
}
