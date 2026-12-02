package dev.localworkbench.phonebridge

import android.content.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.util.UUID

interface TextClipboard {
    fun read(manual:Boolean):String?
    fun write(text:String):Boolean
    fun watch(change:(()->Unit)?)
}
private class AndroidTextClipboard(app:SharingApplication):TextClipboard {
    private val manager=app.getSystemService(ClipboardManager::class.java)
    private var listener:ClipboardManager.OnPrimaryClipChangedListener?=null
    override fun read(manual:Boolean):String? {
        val clip=runCatching { manager.primaryClip }.getOrNull() ?: return null
        if(clip.itemCount!=1 || (!manual && clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)==true))return null
        return clip.getItemAt(0).text?.toString()?.takeIf(PersonalLimits::clip)
    }
    override fun write(text:String)=runCatching { manager.setPrimaryClip(ClipData.newPlainText("PhoneBridge Share",text));true }.getOrDefault(false)
    override fun watch(change:(()->Unit)?) {
        listener?.let(manager::removePrimaryClipChangedListener)
        listener=change?.let { ClipboardManager.OnPrimaryClipChangedListener(it) }
        listener?.let(manager::addPrimaryClipChangedListener)
    }
}

/** Observes Android's clipboard only for an explicitly selected, authenticated peer while Share has focus. */
class PersonalClipboard(private val app:SharingApplication,private val port:TextClipboard=AndroidTextClipboard(app)) {
    var focused=false;private set
    val target=MutableStateFlow("")
    private var pcSession=""
    private var phoneKey=""
    private var starting=""
    private var pending:String?=null
    private var lastHash=""
    private var rememberedPC=""
    private var rememberedHash=""
    private suspend fun awaitFocus()=withTimeoutOrNull(2500) { while(!focused)delay(40);true }==true
    private var registered=false
    fun focus(on:Boolean) {
        focused=on
        if(!on) {
            if(phoneKey.isNotEmpty())app.personal.cancelExchange()
            end()
        } else app.scope.launch { yield();resumePC() }
    }
    fun read(manual:Boolean):String? {
        if(!focused || !app.prefs.value.personal.clipboard)return null
        return port.read(manual)?.takeIf(PersonalLimits::clip)
    }
    fun write(text:String):Boolean {
        if(!focused || !app.prefs.value.personal.clipboard || !PersonalLimits.clip(text))return false
        val hash=digest(text.toByteArray())
        return runCatching {
            val previous=lastHash;lastHash=hash
            try {check(port.write(text))}
            catch(e:Exception){lastHash=previous;throw e}
            if(pcSession.isNotEmpty()){rememberedPC=target.value;rememberedHash=hash}
            true
        }.getOrDefault(false)
    }
    private fun listen() {
        lastHash=read(false)?.toByteArray()?.let(::digest).orEmpty()
        if(!registered) { port.watch(::changed);registered=true }
    }
    private fun changed() {
        if(!focused || !app.prefs.value.personal.clipboard || target.value.isEmpty())return
        val text=read(false) ?: return
        val hash=digest(text.toByteArray());if(hash==lastHash)return
        lastHash=hash
        if(phoneKey.isNotEmpty()) pending=text
        else if(pcSession.isNotEmpty() && savedPC(target.value)) {
            val session=pcSession;val peer=target.value
            app.scope.launch { if(app.link.confirmed(Frame("clipboard.put",obj("session" to session,"text" to text)),5000) && pcSession==session && lastHash==hash){rememberedPC=peer;rememberedHash=hash} }
        }
    }
    fun savedPC(key:String)=key.isNotBlank() && app.link.authenticated && app.link.peerId==key && app.prefs.value.peers.any { it.id==key }
    fun phone(key:String,initiator:Boolean) {
        check(focused && app.prefs.value.shareContacts.any { it.key==key })
        end();phoneKey=key;target.value=key;listen();if(initiator)pending=read(false)
    }
    fun phoneTick(key:String,received:JsonObject?):JsonObject {
        check(focused && phoneKey==key && app.prefs.value.personal.clipboard && app.prefs.value.shareContacts.any { it.key==key })
        val next=pending;pending=null
        if(received!=null && received.s("text").isNotEmpty())check(write(received.s("text")))
        return obj("text" to next)
    }
    suspend fun manual(key:String):Boolean {
        if(!savedPC(key) || !app.personal.authorize(PersonalMode.CLIP,"Send clipboard to the selected PC",key,true))return false
        if(!awaitFocus())return false
        val text=read(true) ?:return false
        return savedPC(key) && app.link.confirmed(Frame("clipboard.put",obj("text" to text)),5000)
    }
    suspend fun startPC(key:String,explicit:Boolean):Boolean {
        if(!focused || !savedPC(key) || !app.prefs.value.personal.clipboard || starting.isNotEmpty())return false
        if(pcSession.isNotEmpty() && target.value==key)return true
        if(!explicit && (app.prefs.value.personal.clipboardLock || app.prefs.value.verifySending || app.prefs.value.verifyReceiving))return false
        if(explicit && !app.personal.authorize(PersonalMode.SYNC,"Sync clipboard with the selected PC",key))return false
        if(!awaitFocus() || !savedPC(key))return false
        end()
        val id=UUID.randomUUID().toString();starting=id
        val ok=app.link.confirmed(Frame("clipboard.sync",obj("session" to id)),5000)
        if(starting!=id || !ok || !focused || !savedPC(key)) {
            if(starting==id)starting=""
            if(ok && savedPC(key))app.link.send(Frame("clipboard.end",obj("session" to id)))
            return false
        }
        starting="";pcSession=id;target.value=key;listen()
        val snapshot=read(false)
        val hash=snapshot?.toByteArray()?.let(::digest)
        val initial=snapshot?.takeIf { rememberedPC!=key || hash!=rememberedHash }
        val ready=app.link.confirmed(Frame("clipboard.ready",obj("session" to id,"initial" to initial)),6000)
        if(!ready || pcSession!=id || !focused || !savedPC(key)){if(pcSession==id)end();return false}
        if(initial!=null && lastHash==hash){rememberedPC=key;rememberedHash=hash.orEmpty()}
        if(explicit)app.settings.edit { it.copy(personal=it.personal.copy(clipboardPC=key)) }
        return true
    }
    fun resumePC() {
        val p=app.prefs.value.personal
        if(focused && p.clipboard && !p.clipboardLock && p.clipboardPC.isNotEmpty() && target.value.isEmpty() && savedPC(p.clipboardPC))
            app.scope.launch { startPC(p.clipboardPC,false) }
    }
    fun disableAuto() { rememberedPC="";rememberedHash="";end(); app.scope.launch { app.settings.edit { it.copy(personal=it.personal.copy(clipboardPC="")) } } }
    fun receive(type:String,body:JsonObject,key:String):Boolean {
        val id=body.s("session")
        if(!savedPC(key) || target.value!=key || pcSession.isEmpty() || id!=pcSession)return false
        if(type=="clipboard.ended") { end(false);return true }
        return type=="clipboard.receive" && write(body.s("text"))
    }
    fun desktopLost() { if(pcSession.isNotEmpty() || starting.isNotEmpty())end(false) }
    fun end(notify:Boolean=true) {
        val pc=target.value;val id=pcSession
        pcSession="";starting="";phoneKey="";pending=null;lastHash="";target.value=""
        if(registered) { port.watch(null);registered=false }
        if(notify && id.isNotEmpty() && savedPC(pc))app.link.send(Frame("clipboard.end",obj("session" to id)))
    }
}
