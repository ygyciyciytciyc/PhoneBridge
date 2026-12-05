package dev.localworkbench.phonebridge

import android.Manifest.permission.*
import android.app.Application
import android.content.Intent
import android.telecom.Call
import androidx.room.Room
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

class Bridge:SharingApplication() {
    override val personalCallInProgress get() = calls.live.value.isNotEmpty()
    val permissions by lazy { PermissionManager(this) }
    val db by lazy { Room.databaseBuilder(this,BridgeDb::class.java,"phonebridge.db").build() }
    val status by lazy { DeviceStatusManager(this) }
    val calls by lazy { CallStateManager(this) }
    val localDialer by lazy { LocalDialerClient(this) }
    val controller by lazy { CallController(this) }
    val video by lazy { VideoCallManager(this) }
    val voip by lazy { VoipCallManager(this) }
    val sync by lazy { SyncManager(this) }
    val interruptions by lazy { InterruptionManager(this) }
    val route=MutableStateFlow(Route.DISCONNECTED)
    val flags=MutableStateFlow(JsonObject(emptyMap()))
    val device=MutableStateFlow(JsonObject(emptyMap()))
    var pendingPair=false
    var notifications:NotificationBridgeService?=null
    var access:CompanionAccessibilityService?=null
    internal var screenService: ScreenShareService? = null
    internal val screenInput = MutableStateFlow<ScreenInputService?>(null)
    internal val screenState = MutableStateFlow(ScreenState())
    var inCall:AuthorizedInCallService?=null
    val telecom=mutableMapOf<String,Call>()
    private var publishedCaps=JsonObject(emptyMap())
    override fun onCreate() {
        super.onCreate()
        scope.launch { calls.live.map { it.isNotEmpty() }.distinctUntilChanged().filter { it }.collect { personal.prioritizeCall() } }
        android.util.Log.i("PhoneBridge","Application started; API "+android.os.Build.VERSION.SDK_INT)
        scope.launch { var previous:Prefs?=null; prefs.collect { p->
            status.phonePermission(); sync.watch(); refresh()
            val old=previous; previous=p
            if(link.authenticated && old!=null) {
                if(old.voip!=p.voip || old.notifications!=p.notifications || old.notificationApps!=p.notificationApps) notifications?.resync()
                if(old.contacts!=p.contacts && p.contacts) sync.request("contacts",true)
                if(old.history!=p.history && p.history) sync.request("history",true)
                if(old.ringtones!=p.ringtones && p.ringtones) sync.request("ringtone",true)
            }
            if(!p.enabled && !pendingPair && link.authenticated) link.stop()
        } }
        scope.launch { interruptions.deactivate(); db.journal().expire(System.currentTimeMillis()-86_400_000)
            db.journal().prune(System.currentTimeMillis()-30L*86_400_000) }
    }
    fun runService() {
        runCatching { startForegroundService(Intent(this,CompanionService::class.java)) }.onFailure {
            notice.value="Open PhoneBridge to resume the desktop connection."
        }
    }
    override fun pair(i:Invitation) {
        if(!permissions.network) { notice.value="Allow local network access in Permissions first."; return }
        pendingPair=true; runService(); link.pair(i)
    }
    fun enable() {
        if(prefs.value.peer==null || !permissions.network) return
        scope.launch { settings.edit { it.copy(enabled=true) }; runService() }
    }
    fun disable() {
        pendingPair=false; link.stop(); set { it.copy(enabled=false) }; stopService(Intent(this,CompanionService::class.java))
    }
    override fun recover() { scope.launch { recoverNow() } }
    suspend fun recoverNow() {
        interruptions.deactivate()
        val p=settings.flow.first()
        if(p.enabled && p.peer!=null && permissions.network) runService()
    }
    fun routeNow() = PresenceManager.direct(link.authenticated,link.beatAt.takeIf { it>0 }?.let {
        android.os.SystemClock.elapsedRealtime()-it })
    fun selectPeer(id:String) {
        if(prefs.value.peers.none { it.id==id }) return
        pendingPair=false;link.stop();scope.launch { settings.edit { it.copy(active=id,enabled=true) };runService() }
    }
    private val smsDrafts by lazy { DesktopSmsDraft(this) }
    private fun canEditContacts() = prefs.value.desktopMode && prefs.value.desktopContactEdits &&
        sync.allowed("contacts") && permissions.has(WRITE_CONTACTS)
    fun capabilities():JsonObject {
        val p=prefs.value
        val local=localDialer.selected
        val native=localDialer.ready.value
        return obj("smsDrafts" to smsDrafts.available(), "contactEditing" to canEditContacts(), "spamManagement" to (native && localDialer.spamManagement), "defaultPhoneIntegration" to native,"cellularSource" to if(local)"phone-app" else "android", "screening" to (p.calls && permissions.screening),"cellularEvents" to (p.calls && (if(local)native else permissions.has(READ_PHONE_STATE))),
            "dial" to (p.calls && (if(local)localDialer.canDial else permissions.has(CALL_PHONE))),"telecomControl" to (p.calls && (if(local)native else permissions.inCall)),
            "phoneBridgeDialer" to (local && native),"maxFiles" to p.fileLimit,
            "recordBackup" to recordBackups.capability(), "recordRestore" to recordBackups.capability(true),
            "ringingCallFallback" to (p.calls && !local && controller.basicTelecom && permissions.screening),
            "transport" to "wifi-p2p","cellularAudioOverWifi" to false,"desktopHfp" to (link.authenticated && link.desktop?.hfp == true),"perCallSilence" to false,
            "desktopExclusive" to interruptions.exclusiveValidated,"contacts" to sync.allowed("contacts"),
            "history" to if(!p.history)"off" else if(permissions.has(READ_CALL_LOG))"provider" else "observed",
            "ringtones" to p.ringtones,"perSimRingtones" to (p.ringtones && p.calls && android.os.Build.VERSION.SDK_INT>=37 && permissions.has(READ_PHONE_STATE)),"notifications" to (p.notifications && permissions.listener),
            "whatsapp" to (p.voip && permissions.listener),"signal" to (p.voip && permissions.listener),"voipProviders" to voip.capabilities(),
            "video" to (p.carrierVideo && (if(local)localDialer.hasVideo else permissions.inCall && telecom.values.any { it.videoCall!=null })),"remoteCamera" to false,
            "screenSharing" to (p.enabled && p.peer != null && link.wifi.route != null),
            "screenInputAccess" to (screenInput.value != null), "screenSharingActive" to screenState.value.active,
            "voicemail" to false)
    }
    override fun refresh() {
        localDialer.reconcile()
        route.value=routeNow()
        val f=permissions.flags(); if(f!=flags.value) { flags.value=f; link.send(Frame("permissions.changed",f)) }
        val s=runCatching { status.snapshot() }.getOrNull()
        if(s!=null && s!=device.value) { device.value=s; link.send(Frame("device.status",s)) }
        val cap=capabilities()
        if(cap!=publishedCaps) { publishedCaps=cap; link.send(Frame("device.capabilities",cap)) }
    }
    fun snapshot() {
        refresh(); link.send(Frame("device.status",device.value)); link.send(Frame("permissions.changed",flags.value))
        link.send(Frame("device.capabilities",capabilities()))
        sendCallsSnapshot()
    }
    fun sendCallsSnapshot() {
        link.send(Frame("call.snapshot",obj("rows" to JsonArray(calls.live.value.values.map {
            JsonObject(wire.encodeToJsonElement(it).jsonObject+("protected" to JsonPrimitive(calls.protected(it.id)))) }))))
    }
    override fun notificationPolicyChanged() { notifications?.resync() }
    override fun onAuthenticated() {
        android.util.Log.i("PhoneBridge","Desktop authenticated over TLS")
        pendingPair=false; link.send(Frame("device.connected",obj("name" to android.os.Build.MODEL,"protocol" to 1)))
        snapshot(); notifications?.resync()
        listOf("contacts","history","ringtone").forEach { sync.request(it,true) }
    }
    override fun resetDesktopSync() = sync.reset()
    override fun onLinkLost() {
        localDialer.close()
        sharing.desktopLost()
        sync.reset()
        route.value=Route.DISCONNECTED
        if(controlsEnabledOnPreviousLink()) scope.launch { interruptions.deactivate() }
    }
    private fun controlsEnabledOnPreviousLink()=prefs.value.zenId.isNotBlank()
    override fun command(f:Frame,peer:String,gen:Int) { scope.launch {
        if(!link.current(peer,gen) || !prefs.value.enabled) return@launch
        val dao=db.journal()
        val item=Receipt(peer,f.id,System.currentTimeMillis())
        val first=dao.reserve(item)!=-1L
        if(!first) { val old=dao.receipt(peer,f.id)
            if(link.current(peer,gen)) link.send(ProtocolManager.reply(f,old?.ok==true,old?.reason?:"duplicate")); return@launch }
        var callFailure: String? = null
        val ok=runCatching {
            if(!link.current(peer,gen) || System.currentTimeMillis()-f.ts !in -ProtocolManager.TTL..ProtocolManager.TTL) false
            else if(localDialer.handles(f)) {
                val result=localDialer.execute(f)
                if(result!="accepted")callFailure=result
                result=="accepted"
            } else when(f.type) {
                "device.status.request"->{ snapshot();true }
                "desktop.mode.set"->{ if(f.payload.b("enabled")) prefs.value.desktopMode else { settings.edit { it.copy(desktopMode=false) };true } }
                "desktop.hfp"->false
                "sms.compose" -> smsDrafts.offer(f.id,f.payload)
                "contacts.edit" -> {
                    if (!canEditContacts()) { callFailure = "Enable desktop contact editing on the phone"; false }
                    else {
                        val saved = withContext(Dispatchers.IO) { runCatching { sync.contacts.edit(f.payload) }.isSuccess }
                        if (!saved) callFailure = "Contact changed or is read-only. Refresh contacts and try again."
                        sync.request("contacts",true)
                        saved
                    }
                }
                "contacts.sync","history.sync","ringtone.sync"->{ val k=f.type.substringBefore('.')
                    if(sync.allowed(k)) { sync.request(k,true);true } else false }
                "notification.action","notification.dismiss","notification.reply"->notifications?.execute(f.type,f.payload)==true
                "call.answer","call.reject" -> {
                    callFailure = controller.incomingControlFailure(f.type, f.payload)
                    callFailure == null
                }
                else->f.type.startsWith("call.") && controller.execute(f.type,f.payload)
            }
        }.getOrDefault(false)
        val reason=if(ok)"accepted" else callFailure ?: "unavailable_or_stale"
        dao.finish(item.copy(ok=ok,reason=reason))
        if(link.current(peer,gen)) link.send(ProtocolManager.reply(f,ok,reason))
    } }
}
