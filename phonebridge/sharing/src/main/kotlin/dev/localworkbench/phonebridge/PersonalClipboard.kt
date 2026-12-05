package dev.localworkbench.phonebridge

import android.content.ComponentName
import android.provider.Settings as AndroidSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.UUID

interface ClipboardPort {
    fun read(manual:Boolean):ClipboardContent?
    fun write(content:ClipboardContent,id:String):Boolean
    fun watch(change:(()->Unit)?)
    fun ownedId():String?=null
    fun clearOwned(id:String) {}
}

class PersonalClipboard(private val app:SharingApplication,private val port:ClipboardPort=AndroidClipboard(app),
                        private val history:ClipboardHistory=app.clipboardHistory, observe:Boolean=true) {
    var focused=false;private set
    val target=MutableStateFlow("")
    private var session=""
    private var phoneKey=""
    private var starting=""
    private var pending:ClipboardContent?=null
    private var last=""
    private var rememberedPC=""
    private var rememberedHash=""
    private var registered=false
    private var capture:Job?=null
    private var lastOwned=""
    private var epoch=0L
    private val incoming=Mutex()
    private val prefs get()=app.prefs.value.personal

    init { if(observe) observeSettings() }
    private fun observeSettings() {
        app.scope.launch {
            app.prefs.map{listOf(it.personal,it.verifySending,it.verifyReceiving,it.peers.map{p->p.id},it.shareContacts.map{p->p.key})}.distinctUntilChanged().collect {settingsChanged()}
        }
        app.contentResolver.registerContentObserver(AndroidSettings.Secure.getUriFor(AndroidSettings.Secure.DEFAULT_INPUT_METHOD), false,
            object:android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                override fun onChange(selfChange:Boolean){keyboardChanged()}
            })
        app.scope.launch {
            history.revision.collectLatest {
                val rows=withContext(Dispatchers.IO){history.list()}
                checkExpiry()
                val due=rows.map{it.expires}.filter{it>0}.minOrNull()
                if(due!=null){delay((due-System.currentTimeMillis()).coerceAtLeast(1));withContext(Dispatchers.IO){history.prune()};checkExpiry()}
            }
        }
    }
    private fun keyboardSelected()=ComponentName.unflattenFromString(
        AndroidSettings.Secure.getString(app.contentResolver,AndroidSettings.Secure.DEFAULT_INPUT_METHOD).orEmpty()
    )==ComponentName(app,ClipboardKeyboard::class.java)
    fun permitted(key:String)=key.isNotBlank() && key !in prefs.clipboardBlocked
    private fun background(key:String):Boolean {
        val p=app.prefs.value
        return p.personal.clipboard && p.personal.clipboardBackground && permitted(key) && !p.personal.clipboardLock &&
            !p.verifySending && !p.verifyReceiving && (key==p.personal.clipboardPC || key==phoneKey)
    }
    private fun canRead()=focused || background(target.value) && keyboardSelected()
    private fun live(key:String)=prefs.clipboard && permitted(key) && (focused || background(key))
    fun savedPC(key:String)=permitted(key) && app.link.authenticated && app.link.peerId==key && app.prefs.value.peers.any{it.id==key}
    private fun knownPhone(key:String)=permitted(key) && app.prefs.value.shareContacts.any{it.key==key}

    fun focus(on:Boolean) {
        focused=on
        if(!on && !background(target.value)){
            if(phoneKey.isNotEmpty())app.personal.cancelExchange()
            end()
        }else {
            listener()
            if(on){app.scope.launch { checkExpiry();if(target.value.isNotEmpty())changed() else resumePC() }}
        }
    }
    fun settingsChanged() {
        val key=target.value
        if(key.isNotEmpty() && (!live(key) || (key==phoneKey && !knownPhone(key)) || (session.isNotEmpty() && !savedPC(key)))) {
            if(phoneKey.isNotEmpty())app.personal.cancelExchange()
            end()
        }
        listener();resumePC()
    }
    fun keyboardChanged() {listener();resumePC();if(registered)changed()}
    private suspend fun checkExpiry(){
        if(!prefs.clipboard || !canRead())return
        val owned=runCatching{port.ownedId()}.getOrNull() ?:return
        if(owned!=lastOwned && !PersonalLimits.id(owned))return
        if(withContext(Dispatchers.IO){!history.contains(owned)} && canRead())runCatching{port.clearOwned(owned)}
    }
    suspend fun readContent(manual:Boolean):ClipboardContent? {
        if(!canRead() || !prefs.clipboard)return null
        val generation=epoch
        val value=withContext(Dispatchers.IO){runCatching{port.read(manual)}.getOrNull()?.takeIf{it.valid()}}
        return value.takeIf{generation==epoch && canRead() && prefs.clipboard}
    }
    suspend fun saveCurrent():Boolean {
        val value=readContent(true) ?:return false
        return remember(value)!=null
    }
    private suspend fun remember(value:ClipboardContent)=withContext(Dispatchers.IO){history.remember(value,prefs.clipboardMinutes)}
    private fun hash(value:ClipboardContent)=digest(wire.encodeToString(value).toByteArray())
    suspend fun applyContent(value:ClipboardContent,key:String?=null):Boolean=incoming.withLock {
        fun allowed()=prefs.clipboard && (if(key==null)focused else live(key) && (savedPC(key) || knownPhone(key)))
        if(!allowed() || !value.valid())return@withLock false
        val id=remember(value) ?:return@withLock false
        if(!allowed())return@withLock false
        val previous=last;last=hash(value)
        if(!runCatching{port.write(value,id)}.getOrDefault(false)){last=previous;return@withLock false}
        lastOwned=id
        if(session.isNotEmpty()){rememberedPC=target.value;rememberedHash=last}
        true
    }
    suspend fun pasteEntry(id:String):Boolean {
        if(!focused || !prefs.clipboard)return false
        val value=withContext(Dispatchers.IO){history.get(id)} ?:return false
        if(!applyContent(value))return false
        if(registered){last="";shareChange(value,target.value)}
        return true
    }
    private fun listener() {
        val active=target.value.isNotEmpty() && live(target.value) && canRead()
        if(active==registered)return
        if(!active){capture?.cancel();port.watch(null)}else port.watch(::changed)
        registered=active
    }
    private fun changed(){
        if(!registered)return
        capture?.cancel()
        capture=app.scope.launch {
            val peer=target.value
            if(lastOwned.isNotEmpty() && port.ownedId()==lastOwned)return@launch
            val value=readContent(false) ?:return@launch
            shareChange(value,peer)
        }
    }
    private fun pcPacket(value:ClipboardContent):JsonObject? =
        if(app.link.desktop?.clipboardRich==true)value.packet() else value.text.takeIf{it.isNotEmpty()}?.let{obj("text" to it)}
    private suspend fun shareChange(value:ClipboardContent,peer:String) {
        if(!registered || peer!=target.value || !live(peer))return
        val h=hash(value)
        if(h==last || remember(value)==null || peer!=target.value || !live(peer))return
        if(phoneKey==peer){last=h;pending=value;return}
        val packet=pcPacket(value) ?:return
        val id=session
        if(id.isNotEmpty() && savedPC(peer)){
            last=h
            if(app.link.confirmed(Frame("clipboard.put",JsonObject(packet+("session" to JsonPrimitive(id)))),7000)){
                if(id==session && last==h){rememberedPC=peer;rememberedHash=h}
            }else if(id==session && last==h)last=""
        }
    }
    suspend fun phone(key:String,initiator:Boolean) {
        check(focused && prefs.clipboard && knownPhone(key))
        end();phoneKey=key;target.value=key
        val initial=readContent(false)
        if(phoneKey!=key || !live(key))error("Clipboard session ended")
        initial?.let {last=hash(it);if(initiator){remember(it);pending=it}}
        listener()
    }
    suspend fun phoneTick(key:String,received:JsonObject?):JsonObject {
        check(knownPhone(key) && phoneKey==key && live(key))
        val next=pending;pending=null
        if(received!=null && (received.containsKey("clip") || received.s("text").isNotEmpty()))
            check(applyContent(requireNotNull(ClipboardContent.fromPacket(received)),key))
        return next?.packet() ?: obj()
    }
    suspend fun manual(key:String):Boolean {
        if(!savedPC(key) || !app.personal.authorize(PersonalMode.CLIP,"Send clipboard to the selected PC",key,true))return false
        if(!awaitFocus())return false
        val value=readContent(true) ?:return false
        if(remember(value)==null || !savedPC(key))return false
        return app.link.confirmed(Frame("clipboard.put",pcPacket(value) ?:return false),7000)
    }
    private suspend fun awaitFocus()=withTimeoutOrNull(2500){while(!focused)delay(40);true}==true
    suspend fun startPC(key:String,explicit:Boolean):Boolean {
        if(!live(key) || !savedPC(key) || starting.isNotEmpty())return false
        if(session.isNotEmpty() && target.value==key)return true
        val p=app.prefs.value
        if(!explicit && (prefs.clipboardLock || p.verifySending || p.verifyReceiving))return false
        if(explicit && (!app.personal.authorize(PersonalMode.SYNC,"Sync clipboard with the selected PC",key) || !awaitFocus()))return false
        if(!live(key) || !savedPC(key))return false
        end();val id=UUID.randomUUID().toString();starting=id
        val ok=app.link.confirmed(Frame("clipboard.sync",obj("session" to id,"rich" to true)),5000)
        if(starting!=id || !ok || !live(key) || !savedPC(key)){
            if(starting==id)starting=""
            if(ok && savedPC(key))app.link.send(Frame("clipboard.end",obj("session" to id)))
            return false
        }
        starting="";session=id;target.value=key
        val sample=readContent(false)
        val h=sample?.let(::hash)
        val initial=sample?.takeIf{(rememberedPC!=key || rememberedHash!=h) && pcPacket(it)!=null}
        if(session!=id || !live(key) || !savedPC(key))return false
        if(sample!=null)last=h.orEmpty()
        if(initial!=null)remember(initial)
        if(session!=id || !live(key) || !savedPC(key))return false
        val fields=if(initial==null)obj("session" to id) else obj("session" to id,"initial" to initial.text.takeIf{it.isNotEmpty()},"initialClip" to pcPacket(initial)?.get("clip"))
        if(!app.link.confirmed(Frame("clipboard.ready",fields),7000) || session!=id || !live(key) || !savedPC(key)){
            if(session==id)end();return false
        }
        if(initial!=null && last==h){rememberedPC=key;rememberedHash=h.orEmpty()}
        if(explicit)app.settings.edit{it.copy(personal=it.personal.copy(clipboardPC=key))}
        listener();return true
    }
    fun resumePC(){
        val key=prefs.clipboardPC
        if(app.link.desktop?.clipboardAllowed==true && key.isNotEmpty() && target.value.isEmpty() && starting.isEmpty() && live(key) && savedPC(key))app.scope.launch{startPC(key,false)}
    }
    fun disableAuto(){rememberedPC="";rememberedHash="";end();app.set{it.copy(personal=it.personal.copy(clipboardPC=""))}}
    suspend fun receive(type:String,body:JsonObject,key:String):Boolean {
        if(!savedPC(key) || target.value!=key || session.isEmpty() || body.s("session")!=session)return false
        if(type=="clipboard.ended"){end(false);return true}
        if(type!="clipboard.receive" || !live(key))return false
        return ClipboardContent.fromPacket(body)?.let {applyContent(it,key)} ?:false
    }
    fun end(notify:Boolean=true) {
        val pc=target.value;val id=session
        epoch++;capture?.cancel();session="";starting="";phoneKey="";pending=null;last="";target.value=""
        if(registered){port.watch(null);registered=false}
        if(notify && id.isNotEmpty() && savedPC(pc))app.link.send(Frame("clipboard.end",obj("session" to id)))
    }
    fun desktopLost(){if(session.isNotEmpty() || starting.isNotEmpty())end(false)}
}
