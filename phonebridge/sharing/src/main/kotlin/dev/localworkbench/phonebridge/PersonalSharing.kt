package dev.localworkbench.phonebridge

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.io.Closeable
import java.util.UUID

/** User consent and active recipient live here for both the standalone launcher and Companion. */
class PersonalSharing(private val app:SharingApplication) {
    val location=LiveLocation(app)
    val clip=PersonalClipboard(app)
    val armed=MutableStateFlow<PersonalMode?>(null)
    val busy=MutableStateFlow(false)
    val message=MutableStateFlow("")
    val pin=MutableStateFlow("")
    val incomingLink=MutableStateFlow("")
    val approval=MutableStateFlow("")
    var minutes=15
    @Volatile private var screen:PersonalMode?=null
    val navigate=MutableStateFlow<PersonalMode?>(null)
    private var homeReception=false
    private var answer:CompletableDeferred<Boolean>?=null
    private var inMode:PersonalMode?=null
    private var nearbyExchange=false
    private var exchange:Job?=null
    private var offerJob:Job?=null
    @Volatile private var socket:Closeable?=null
    private val seen=LinkedHashSet<String>()
    private fun fresh(id:String):Boolean {
        if(id in seen)return false
        if(seen.size>=256)seen.remove(seen.first())
        seen.add(id);return true
    }
    fun screen(mode:PersonalMode?,home:Boolean=false) {
        homeReception=home
        if(screen!=mode) {
            if(armed.value?.setting!=mode?.setting)armed.value=null
            if(mode==null)answer?.complete(false)
            screen=mode
        }
        app.sharing.lookForPersonal(mode!=null && armed.value!=null && armed.value!=PersonalMode.CONTACT)
    }
    fun tapVisible()=(screen!=null || homeReception) && app.ownsShareDiscovery && app.sharing.personalAvailable() &&
        app.prefs.value.shareName.isNotBlank() && ((homeReception && enabled(PersonalMode.LOCATION)) || screen==PersonalMode.LOCATION || armed.value==PersonalMode.CONTACT)
    private fun enabled(m:PersonalMode)=app.prefs.value.personal.enabled(m) && app.ownsShareDiscovery
    fun canReceive(mode:PersonalMode,peer:ShareContact,viaTap:Boolean=false):Boolean {
        if(!enabled(mode) || (screen?.setting!=mode.setting && !(homeReception && mode!=PersonalMode.CONTACT)) || !app.sharing.personalAvailable() || busy.value || !clip.focused)return false
        return when(mode) {
            PersonalMode.CONTACT -> viaTap && armed.value==mode && app.prefs.value.personal.card.valid()
            PersonalMode.LOCATION -> armed.value==null && location.view.value.id.isEmpty()
            PersonalMode.PIN -> armed.value==null
            PersonalMode.CLIP, PersonalMode.SYNC -> !viaTap && clip.permitted(peer.key) && armed.value==null && app.sharing.contacts().any { it.key==peer.key }
        }
    }
    suspend fun authorize(mode:PersonalMode,details:String,binding:String,sending:Boolean?=null):Boolean {
        val prefs=app.loadedPrefs()
        val p=prefs.personal
        if(!p.enabled(mode))return false
        val global=(sending!=false && prefs.verifySending) || (sending!=true && prefs.verifyReceiving)
        if((p.locked(mode) || global) && !app.transferApproval.verify("Verify "+mode.setting.title.lowercase(),details,
                "personal/"+mode.name+"/"+binding+"/"+UUID.randomUUID()))return false
        return enabled(mode)
    }
    fun setting(mode:PersonalMode,on:Boolean,lock:Boolean) {
        app.scope.launch {
            if(lock && !app.transferApproval.verify("Change biometric protection",mode.title,"personal-setting/"+mode.name+"/"+on)) {
                message.value="Biometric settings were kept";return@launch
            }
            if(!on && !lock || lock) {
                if(mode.setting==PersonalMode.LOCATION)endLocation()
                if(mode.setting==PersonalMode.CLIP)clip.disableAuto()
                if(screen?.setting==mode.setting){ armed.value=null;cancelExchange() }
            }
            app.settings.edit { it.copy(personal=it.personal.switch(mode,on,lock)) }
        }
    }
    fun arm(mode:PersonalMode) {
        if(!enabled(mode) || busy.value)return
        if(mode==PersonalMode.CONTACT && !app.prefs.value.personal.card.valid()) { message.value="Save at least one field on your card first";return }
        if(mode==PersonalMode.LOCATION && (!location.permitted() || !PersonalLimits.minutes(minutes))) {
            message.value="Choose a duration and allow location first";return
        }
        if(mode==PersonalMode.PIN && !MapPin.valid(pin.value))return
        armed.value=mode
        message.value=when(mode){
            PersonalMode.CONTACT -> "Ready to exchange cards. Open Contact card on the other phone and arm it too."
            PersonalMode.CLIP,PersonalMode.SYNC -> "Choose a saved phone or your connected PC."
            else -> "Tap a receiving phone or choose a saved phone."
        }
        app.sharing.lookForPersonal(mode!=PersonalMode.CONTACT)
    }
    fun prioritizeCall() {
        if(nearbyExchange || offerJob?.isActive==true) {
            cancelExchange();message.value="Nearby sharing paused for the phone call"
        }
    }
    fun cancelExchange() {
        answer?.complete(false);offerJob?.cancel();exchange?.cancel()
        runCatching { socket?.close() };armed.value=null
    }
    fun endLocation() { if(armed.value?.setting==PersonalMode.LOCATION || inMode?.setting==PersonalMode.LOCATION)cancelExchange(); location.stop() }
    fun respond(ok:Boolean) { answer?.complete(ok) }
    private suspend fun permit(text:String):Boolean {
        if(answer!=null)return false
        val wait=CompletableDeferred<Boolean>();answer=wait;approval.value=text
        return try { withTimeoutOrNull(45_000){wait.await()}==true } finally {answer=null;approval.value=""}
    }
    fun saved(peer:ShareContact) {
        val mode=armed.value ?:return
        if(mode==PersonalMode.CONTACT || busy.value || offerJob?.isActive==true || app.sharing.contacts().none { it.key==peer.key })return
        offerJob=app.scope.launch {
            message.value="Contacting "+peer.name
            try {
                val g=ShareKeys.grant(ShareKeys.pair(peer.key))
                check(app.sharing.offerPersonal(peer,g,mode)) { "No nearby connection to this phone." }
                check(beginPhone(peer,g,mode,true)) { "Sharing is no longer available." }
            } catch(e:CancellationException){throw e} catch(e:Exception){message.value=e.message ?: "Could not connect"}
        }
    }
    fun beginPhone(peer:ShareContact,g:ShareGrant,mode:PersonalMode,owner:Boolean,tap:Boolean=false):Boolean {
        if(busy.value || !enabled(mode) || !app.sharing.personalAvailable() || !fresh(g.id))return false
        if(mode==PersonalMode.LOCATION && location.view.value.id.isNotEmpty())return false
        if(owner && (armed.value!=mode || screen?.setting!=mode.setting) || !owner && !canReceive(mode,peer,tap))return false
        if(mode==PersonalMode.CONTACT && !tap || mode.setting==PersonalMode.CLIP &&
            (tap || !clip.permitted(peer.key) || app.sharing.contacts().none { it.key==peer.key }))return false
        busy.value=true;inMode=mode;nearbyExchange=true
        exchange=app.scope.launch {
            var ok=false
            try {
                if(!owner && mode!=PersonalMode.CONTACT && !permit("Accept "+mode.title.lowercase()+" from "+peer.name+"?"))return@launch
                check(authorize(mode,mode.title+" with "+peer.name,peer.key+"/"+g.id,if(mode==PersonalMode.CONTACT || mode==PersonalMode.SYNC)null else owner)) { "Verification was cancelled" }
                check((screen?.setting==mode.setting || (!owner && homeReception && mode!=PersonalMode.CONTACT)) && enabled(mode)) { "Sharing was closed" }
                if(!owner)navigate.value=mode.setting
                if(mode==PersonalMode.LOCATION && owner)location.prepare(minutes)
                if(mode.setting==PersonalMode.CLIP)withTimeout(3500) { while(!clip.focused)delay(40) }
                val outboundClip=if(owner && mode==PersonalMode.CLIP)clip.readContent(true) ?:error("Copy a supported item and keep Share open") else null
                if(mode==PersonalMode.SYNC)clip.phone(peer.key,owner)
                message.value="Connecting to "+peer.name+" over Wi-Fi Direct"
                val reply=app.sharing.personalGroup(g,owner) { route ->
                    PersonalSocket.exchange(route,g,owner,mode,{socket=it},{
                        check(enabled(mode))
                        when(mode) {
                            PersonalMode.LOCATION->location.offer(peer,route)
                            PersonalMode.PIN->obj("link" to pin.value)
                            PersonalMode.CONTACT->obj("card" to wire.encodeToJsonElement(app.prefs.value.personal.card))
                            PersonalMode.CLIP->requireNotNull(outboundClip).also { check(clip.permitted(peer.key));withContext(Dispatchers.IO){app.clipboardHistory.remember(it,app.prefs.value.personal.clipboardMinutes)} }.packet()
                            PersonalMode.SYNC->obj("sync" to true)
                        }
                    },{ data ->
                        check(enabled(mode))
                        when(mode) {
                            PersonalMode.LOCATION->location.answer(peer,data,route)
                            PersonalMode.CONTACT->{ saveCard(peer,data);obj("ok" to true,"card" to wire.encodeToJsonElement(app.prefs.value.personal.card)) }
                            PersonalMode.PIN->{ val link=data.s("link");require(MapPin.valid(link)); app.settings.edit {it.copy(personal=it.personal.copy(lastPin=link,lastSender=peer.name))};obj("ok" to true) }
                            PersonalMode.CLIP->obj("ok" to (ClipboardContent.fromPacket(data)?.let{clip.applyContent(it,peer.key)}==true))
                            PersonalMode.SYNC->obj("ok" to data.b("sync"))
                        }
                    },{clip.phoneTick(peer.key,it)})
                }
                check(enabled(mode))
                if(mode==PersonalMode.LOCATION) { if(owner)location.finish(peer,reply) }
                else { check(reply.b("ok")) { "The other phone declined the share" }; if(mode==PersonalMode.CONTACT && owner)saveCard(peer,reply) }
                if(tap)app.sharing.rememberPersonal(peer)
                ok=true;message.value=when(mode){PersonalMode.CONTACT->"Contact cards exchanged";PersonalMode.LOCATION->"Direct location connection prepared";else->if(owner)"Delivered to "+peer.name else "Received from "+peer.name}
            } catch(e:TimeoutCancellationException){message.value="The nearby sharing connection timed out"}
            catch(e:CancellationException){message.value="Sharing stopped";throw e}
            catch(e:Exception){message.value=e.message?.take(110) ?: "Share ended before delivery"}
            finally {
                if(!ok && mode==PersonalMode.LOCATION) location.stop("Location connection ended",false)
                if(mode==PersonalMode.SYNC)clip.end()
                socket=null;armed.value=null;busy.value=false;inMode=null;nearbyExchange=false;app.sharing.lookForPersonal(false)
            }
        }
        return true
    }
    private suspend fun saveCard(peer:ShareContact,data:JsonObject) {
        val card=wire.decodeFromJsonElement<ContactCard>(data.getValue("card"));require(card.valid())
        app.settings.edit { it.copy(personal=it.personal.copy(lastCard=card,lastSender=peer.name)) }
    }
    fun remote(peer:ShareContact) {
        val mode=armed.value ?:return
        if(location.view.value.id.isNotEmpty()) { message.value="Finish the current location session first";return }
        if(mode.setting!=PersonalMode.LOCATION || busy.value || app.sharing.contacts().none { it.key==peer.key })return
        busy.value=true;inMode=PersonalMode.LOCATION
        exchange=app.scope.launch {
            try {
                check(authorize(mode,"Share "+mode.title.lowercase()+" with "+peer.name,peer.key,true))
                if(mode==PersonalMode.PIN)location.preparePin(pin.value) else location.prepare(minutes)
                location.invitation(LocationInvitation.encode(peer,location.offer(peer)))
                message.value="Send this private invitation to "+peer.name
            } catch(e:Exception){location.stop("Could not prepare direct connection");message.value="Could not prepare the invitation"}
            finally {armed.value=null;busy.value=false;inMode=null;app.sharing.lookForPersonal(false)}
        }
    }
    fun openRemote() {
        val text=incomingLink.value
        if(text.isEmpty() || !enabled(PersonalMode.LOCATION) || busy.value)return
        busy.value=true;inMode=PersonalMode.LOCATION
        exchange=app.scope.launch {
            var started=false
            try {
                val (peer,msg)=LocationInvitation.decode(text,app.sharing.contacts())
                require(msg.l("expires")>System.currentTimeMillis() && PersonalLimits.id(msg.s("id")))
                if(msg.s("kind")=="answer") location.finish(peer,msg)
                else {
                    check(location.view.value.id.isEmpty() && msg.s("kind")=="offer" && fresh(msg.s("id")))
                    val mode=if(msg.s("content")=="pin")PersonalMode.PIN else PersonalMode.LOCATION
                    check(permit("Accept "+mode.title.lowercase()+" from "+peer.name+"?") && authorize(mode,"Receive "+mode.title.lowercase()+" from "+peer.name,peer.key,false))
                    val reply=location.answer(peer,msg);started=true
                    location.invitation(LocationInvitation.encode(peer,reply))
                }
            } catch(e:Exception){if(started)location.stop();message.value="This invitation was declined, expired or could not be authenticated"}
            finally {incomingLink.value="";busy.value=false;inMode=null}
        }
    }
}
