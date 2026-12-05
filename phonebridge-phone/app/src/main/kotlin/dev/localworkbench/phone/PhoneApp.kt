package dev.localworkbench.phone

import androidx.core.content.edit

import android.app.Application
import android.app.role.RoleManager
import android.telecom.*
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import java.util.UUID

class PhoneApp:Application(){
    val book by lazy { PhoneData(this) }
    internal val dtmfProfiles by lazy { DtmfProfileStore(getSharedPreferences("dtmf_profiles", MODE_PRIVATE)) }
    internal val smsLedger by lazy { SmsLedger(this) }
    internal val spam by lazy { SpamProtection(this, book) }
    val calls by lazy { CallsState(this) }
    var localCalls: LocalCallService? by mutableStateOf(null)
    val display by lazy { CarrierDisplay(this) }
    var previewCallId by mutableStateOf<String?>(null)
    val main=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    val quiet by lazy { CallQuiet(this) }
    val recording by lazy { Recordings(this) }
    override fun onCreate(){super.onCreate(); DialerStyle.importLegacyCallBackground(book.prefs); quiet.update(false); retireOldDesktopIdentity()}
    private fun retireOldDesktopIdentity() {
        val migration=getSharedPreferences("app_migrations",MODE_PRIVATE)
        if(migration.getBoolean("local_calls_only",false))return
        main.launch(Dispatchers.IO){
            deleteSharedPreferences("trusted_desktop")
            deleteSharedPreferences("remote_commands")
            val removed=runCatching {
                val keys=java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
                if(keys.containsAlias("standalone.phone.sign.v1"))keys.deleteEntry("standalone.phone.sign.v1")
            }.isSuccess
            if(removed)migration.edit { putBoolean("local_calls_only",true) }
        }
    }
    fun role(name:String=RoleManager.ROLE_DIALER)=getSystemService(RoleManager::class.java).isRoleHeld(name)
}
data class Line(val key:String,val label:String,val handle:PhoneAccountHandle,val video:Boolean)
private fun PhoneAccount.isSimLine() =
    hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) && supportsUriScheme(PhoneAccount.SCHEME_TEL)
fun Context.isSimLine(handle: PhoneAccountHandle?): Boolean {
    if (handle == null) return false
    return try { getSystemService(TelecomManager::class.java).getPhoneAccount(handle)?.isSimLine() == true }
    catch (_: SecurityException) { false }
}
fun Context.lines():List<Line> = try {
    val tm=getSystemService(TelecomManager::class.java)
    tm.callCapablePhoneAccounts.mapNotNull { handle ->
        tm.getPhoneAccount(handle)?.takeIf { it.isSimLine() }?.let { account ->
            Line(handle.componentName.flattenToString()+"/"+handle.id, account.label.toString(), handle,
                account.hasCapabilities(PhoneAccount.CAPABILITY_VIDEO_CALLING))
        }
    }
} catch (_:SecurityException) { emptyList() }
fun PhoneApp.place(raw:String,video:Boolean,line:Line?,videoState:Int=VideoProfile.STATE_BIDIRECTIONAL):Boolean {
    val n=dialString(raw);if(n.isBlank())return false
    val tm=getSystemService(TelecomManager::class.java)
    val bundle=Bundle()
    if(!emergency(n)){
        line?.let{bundle.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE,it.handle)}
        if(video)bundle.putInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE,if(localCalls?.desktopVideoEnabled == true) VideoProfile.STATE_RX_ENABLED else videoState)
        // Telecom routes dialed MMI and supplementary-service strings to the selected SIM.
    }
    try { tm.placeCall(Uri.fromParts("tel",n,null),bundle) } catch (denied:SecurityException) {
        if(emergency(n))throw denied
        return false
    }
    return true
}
data class Entry(val id:String,val call:Call){
    internal var keypadGeneration by mutableIntStateOf(0)
    internal var screening: SpamDecision? = null
    val details get()=call.details
    val state get()=details.state
    val number get()=if(details.handlePresentation==TelecomManager.PRESENTATION_ALLOWED) details.handle?.schemeSpecificPart.orEmpty() else ""
    val name get()=details.contactDisplayName?.takeIf{it.isNotBlank()} ?: details.callerDisplayName?.takeIf{details.callerDisplayNamePresentation==TelecomManager.PRESENTATION_ALLOWED && it.isNotBlank()} ?: number.ifBlank{"Private caller"}
    val incoming get()=state==Call.STATE_RINGING || state==Call.STATE_SIMULATED_RINGING
    val isVideo get()=VideoProfile.isVideo(details.videoState)
    fun emergency(ctx:Context)=details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) || details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) || (number.isNotBlank() && ctx.emergency(number))
}
fun phaseLabel(s:Int)=when(s){Call.STATE_ACTIVE->"In call"; Call.STATE_RINGING,Call.STATE_SIMULATED_RINGING->"Incoming call";Call.STATE_DIALING->"Dialing";Call.STATE_HOLDING->"On hold";Call.STATE_CONNECTING->"Connecting";Call.STATE_DISCONNECTING->"Ending call";Call.STATE_SELECT_PHONE_ACCOUNT->"Choose a SIM";Call.STATE_DISCONNECTED->"Call ended";else->"Phone call"}
class CallsState(val app:PhoneApp){
    val entries=mutableStateListOf<Entry>()
    var revision by mutableIntStateOf(0)
    private var selected by mutableStateOf("")
    fun select(id: String) {
        if (selected == id) return
        current()?.let { it.keypadGeneration++ }
        selected = id
    }
    var service:PhoneService?=null
    var muted by mutableStateOf(false)
    var endpoints by mutableStateOf(emptyList<CallEndpoint>())
    var endpoint by mutableStateOf<CallEndpoint?>(null)
    var canAdd by mutableStateOf(false)
    val peerAspects=mutableStateMapOf<String,Float>()
    val upgrades=mutableStateMapOf<String,VideoProfile>()
    val videoRequestedAt=mutableStateMapOf<String,Long>()
    fun requestVideo(e: Entry, state: Int): Boolean {
        val provider = e.call.videoCall ?: return false
        if (e.id in videoRequestedAt || e.isVideo || e.state != Call.STATE_ACTIVE) return false
        provider.sendSessionModifyRequest(VideoProfile(state))
        videoRequestedAt[e.id] = android.os.SystemClock.elapsedRealtime()
        notifyChange()
        return true
    }
    val rttRequests=mutableStateMapOf<String,Int>()
    val waits=mutableStateMapOf<String,String>()
    var message by mutableStateOf("")
    fun add(c:Call):Entry {val e=Entry(UUID.randomUUID().toString(),c);if(e.incoming || entries.isEmpty())select(e.id);entries.add(e);return e}
    fun current():Entry? {revision;return entries.find{it.id==selected}?:entries.firstOrNull{it.incoming}?:entries.firstOrNull()}
    fun route(e:CallEndpoint,after:()->Unit={}) {
        if(endpoints.none{it.identifier==e.identifier}) {message="Audio device disconnected";return}
        service?.requestCallEndpointChange(e,app.mainExecutor,object:android.os.OutcomeReceiver<Void,CallEndpointException>{
            override fun onResult(result:Void?){after()}
            override fun onError(error:CallEndpointException){message="Android could not switch the audio device"}
        })
    }
    fun dtmf(e: Entry, char: Char): Boolean {
        val phone = service ?: return false
        if (char !in DTMF_KEYS || e !in entries || e.state != Call.STATE_ACTIVE) return false
        phone.tone(e, char)
        return true
    }
    fun notifyChange(){revision++;app.localCalls?.snapshot()}
}
