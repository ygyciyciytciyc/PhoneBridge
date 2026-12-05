package dev.localworkbench.phonebridge

import android.app.*
import android.content.Intent
import android.service.notification.*
import kotlinx.serialization.json.*
import java.util.UUID

private data class Exposed(val token:String, val action:Notification.Action, val index:Int)
private data class Entry(val sbn:StatusBarNotification,val actions:List<Exposed>, val mirrored:Boolean)
class NotificationBridgeService: NotificationListenerService() {
    private val app get()=application as Bridge
    private val entries=mutableMapOf<String,Entry>()
    private fun token(s:StatusBarNotification)=digest(s.key.toByteArray())
    private fun private(s:StatusBarNotification)=getSystemService(KeyguardManager::class.java).isDeviceLocked && s.notification.visibility!=Notification.VISIBILITY_PUBLIC
    override fun onListenerConnected() { app.notifications=this; if(app.link.authenticated) resync(); app.refresh() }
    override fun onListenerDisconnected() { entries.clear(); app.voip.clear();app.link.send(Frame("notification.reset")); app.notifications=null; app.refresh() }
    fun resync() {
        entries.clear()
        app.link.send(Frame("notification.reset"))
        if(!app.link.authenticated || !app.prefs.value.enabled) return
        val p=app.prefs.value
        if(!p.notifications && !p.voip) {app.voip.clear();return}
        val active=activeNotifications.orEmpty().filter { it.packageName in p.notificationApps || p.voip && it.packageName in VoipCallManager.providers }
        val activeCalls=active.filter { p.voip && it.packageName in VoipCallManager.providers && it.notification.visibility!=Notification.VISIBILITY_SECRET }
        app.voip.retain(activeCalls.map(::token).toSet());active.forEach(::onNotificationPosted)
    }
    override fun onNotificationPosted(s:StatusBarNotification) {
        val p=app.prefs.value
        if(!p.enabled || !app.link.authenticated || s.packageName==packageName) return
        if(s.notification.visibility==Notification.VISIBILITY_SECRET) { onNotificationRemoved(s);return }
        val n=s.notification; val key=token(s)
        val isCall=n.category==Notification.CATEGORY_CALL || n.extras.containsKey(Notification.EXTRA_CALL_TYPE)
        val voip=isCall && p.voip && s.packageName in VoipCallManager.providers
        if(!voip && (!p.notifications || app.link.desktop?.mirrorNotifications==false || s.packageName !in p.notificationApps || isCall)) {onNotificationRemoved(s);return}
        val redacted=private(s); val public=if(redacted)n.publicVersion else n
        val title=public?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(240)
        val text=public?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.take(2048)
        val actions=n.actions.orEmpty().mapIndexedNotNull { i,a->
            if(a.actionIntent?.creatorPackage!=s.packageName || (redacted && !voip)) null else Exposed(UUID.randomUUID().toString(),a,i)
        }
        val update=entries.containsKey(key)
        entries[key]=Entry(s,actions,!voip)
        if(voip) {
            val person=n.extras.getParcelable(Notification.EXTRA_CALL_PERSON,android.app.Person::class.java)?.name?.toString()
            app.voip.post(key,s.packageName,n,if(redacted)null else person?:title,actions.map { it.action }); return
        }
        val pkg=s.packageName
        val label=runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg,0)).toString() }.getOrDefault(pkg)
        val icon=runCatching {
            val drawable=n.smallIcon?.loadDrawable(this) ?: return@runCatching null
            val bitmap=android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
            drawable.setBounds(0,0,32,32); drawable.draw(android.graphics.Canvas(bitmap))
            java.io.ByteArrayOutputStream().use { out->bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out); b64(out.toByteArray()) }
        }.getOrNull()
        app.link.send(Frame(if(update)"notification.updated" else "notification.posted", obj("id" to key,"app" to label,"package" to pkg,
            "iconPng" to icon,"title" to title,"text" to text,"redacted" to redacted,"at" to s.postTime,"dismissible" to s.isClearable,
            "actions" to JsonArray(actions.map { obj("id" to it.token,"label" to it.action.title?.toString()?.take(80),
                "reply" to it.action.remoteInputs.orEmpty().any { r->r.allowFreeFormInput }) }))))
    }
    override fun onNotificationRemoved(s:StatusBarNotification) {
        val key=token(s); val e=entries.remove(key)?:return
        if(e.mirrored) app.link.send(Frame("notification.removed",obj("id" to key))) else app.voip.remove(key)
    }
    fun execute(type:String,p:JsonObject):Boolean {
        val e=entries[p.s("id")]?:return false
        if(!e.mirrored || app.link.desktop?.mirrorNotifications==false || !app.prefs.value.notifications || e.sbn.packageName !in app.prefs.value.notificationApps) return false
        if(type=="notification.dismiss") { if(!e.sbn.isClearable) return false; cancelNotification(e.sbn.key); return true }
        val a=e.actions.firstOrNull { it.token==p.s("action") }?.action?:return false
        if(private(e.sbn) || a.isAuthenticationRequired && getSystemService(KeyguardManager::class.java).isDeviceLocked) return false
        if(type=="notification.reply") {
            val input=a.remoteInputs.orEmpty().firstOrNull { it.allowFreeFormInput }?:return false
            val text=p.s("text"); if(text.isBlank() || text.length>2000) return false
            val intent=Intent(); RemoteInput.addResultsToIntent(arrayOf(input),intent,android.os.Bundle().apply { putCharSequence(input.resultKey,text) })
            a.actionIntent.send(this,0,intent)
        } else if(type=="notification.action" && a.remoteInputs.isNullOrEmpty()) a.actionIntent.send() else return false
        return true
    }
    fun voipAction(type:String,id:String):Boolean {
        val key=app.voip.key(id)?:return false; val e=entries[key]?:return false
        val a=e.actions.singleOrNull { app.voip.kind(it.action)==type }?.action?:return false
        if(a.isAuthenticationRequired && getSystemService(KeyguardManager::class.java).isDeviceLocked) return false
        a.actionIntent.send(); return true
    }
}
class VoipCallManager(private val app:Bridge) {
    companion object { val providers=mapOf("com.whatsapp" to "whatsapp","org.thoughtcrime.securesms" to "signal") }
    private val active=mutableMapOf<String,String>()
    fun key(id:String)=active.entries.firstOrNull { it.value==id }?.key
    fun kind(a:Notification.Action):String?=when(a.title?.toString()?.trim()?.lowercase()) {
        "answer","accept","annehmen","antworten"->"call.answer"
        "decline","reject","ablehnen"->"call.reject"
        "end call","hang up","auflegen","beenden"->"call.hangup"
        else->null
    }
    fun phase(n:Notification,caps:List<String>):Phase? {
        val style=n.extras.getInt(Notification.EXTRA_CALL_TYPE,Notification.CallStyle.CALL_TYPE_UNKNOWN)
        return when { style==Notification.CallStyle.CALL_TYPE_INCOMING || "call.answer" in caps->Phase.INCOMING
            style==Notification.CallStyle.CALL_TYPE_ONGOING || "call.hangup" in caps->Phase.ACTIVE; else->null }
    }
    fun post(key:String,pkg:String,n:Notification,title:String?,actions:List<Notification.Action>) {
        val caps=actions.mapNotNull(::kind).distinct()
        val phase=phase(n,caps)?:return
        val s=app.calls.observe("voip:$key",CallSession(provider=providers[pkg]?:return,direction=if(phase==Phase.INCOMING)"incoming" else "unknown",
            contactName=title,state=phase,videoState=if(n.extras.containsKey(Notification.EXTRA_CALL_IS_VIDEO))
                if(n.extras.getBoolean(Notification.EXTRA_CALL_IS_VIDEO))"video" else "voice" else "unknown",
            capabilities=caps.map { it.removePrefix("call.") }),merge=false)
        active[key]=s.id
    }
    fun remove(key:String) { active.remove(key); app.calls.endSource("voip:$key") }
    fun retain(keys:Set<String>) { (active.keys-keys).forEach(::remove) }
    fun clear() { retain(emptySet()) }
    fun capabilities()=JsonObject(providers.values.associateWith { provider->
        val authorized=app.prefs.value.voip && app.permissions.listener
        obj("observing" to authorized,"actions" to ids(if(authorized)app.calls.live.value.values.filter { it.provider==provider }.flatMap {it.capabilities}.distinct() else emptyList()))
    })
}
