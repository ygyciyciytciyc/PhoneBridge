package dev.localworkbench.phonebridge

import android.Manifest.permission.*
import android.database.ContentObserver
import android.net.Uri
import android.os.*
import android.provider.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.serialization.json.*

class SyncManager(private val app:Bridge) {
    val contacts=ContactSyncManager(app)
    private val history=CallHistorySyncManager(app); private val tones=RingtoneSyncManager(app)
    private val mutex=Mutex()
    private val baseline=mutableMapOf<String,Map<String,JsonObject>>()
    private val observers=mutableListOf<ContentObserver>(); private val jobs=mutableMapOf<String,Job>()
    private var epoch=0
    fun reset() { epoch++; baseline.clear(); jobs.values.forEach { it.cancel() }; jobs.clear() }
    fun stop() { observers.forEach { runCatching { app.contentResolver.unregisterContentObserver(it) } }; observers.clear(); reset() }
    fun watch() {
        observers.forEach { runCatching { app.contentResolver.unregisterContentObserver(it) } }; observers.clear()
        if(!app.prefs.value.enabled) return
        fun register(uri:Uri,vararg kinds:String) {
            val o=object:ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange:Boolean) { kinds.forEach { request(it) } }
            }
            if(runCatching { app.contentResolver.registerContentObserver(uri,true,o) }.isSuccess) observers+=o
        }
        if(allowed("contacts")) register(ContactsContract.Contacts.CONTENT_URI,"contacts","ringtone")
        if(allowed("history") && app.permissions.has(READ_CALL_LOG)) register(CallLog.Calls.CONTENT_URI,"history")
        if(allowed("ringtone")) register(android.provider.Settings.System.getUriFor(android.provider.Settings.System.RINGTONE),"ringtone")
    }
    fun allowed(kind:String)=when(kind) {
        "contacts"->app.prefs.value.contacts && app.permissions.has(READ_CONTACTS)
        "history"->app.prefs.value.history
        "ringtone"->app.prefs.value.ringtones
        else->false
    }
    fun request(kind:String,full:Boolean=false) {
        if(!app.link.authenticated || !allowed(kind)) return
        jobs[kind]?.cancel()
        jobs[kind]=app.scope.launch { delay(if(full) 0 else 300); runCatching { run(kind,full) }.onFailure {
            if(it !is CancellationException) app.link.send(Frame("sync.error",obj("kind" to kind,"reason" to "source_or_transport_unavailable"))) } }
    }
    suspend fun run(kind:String,full:Boolean):Boolean=mutex.withLock {
        if(!allowed(kind) || !app.link.authenticated) return@withLock false
        val session=epoch; val peer=app.link.peerId
        fun valid()=session==epoch && peer==app.link.peerId && allowed(kind) && app.link.authenticated
        suspend fun emit(f:Frame) { check(valid() && app.link.confirmed(f,8_000)) }
        suspend fun asset(uri:Uri,cap:Int,kindOfFile:String):String? {
            if(!valid()) error("Session changed")
            val bytes=withContext(Dispatchers.IO) { runCatching { app.contentResolver.openInputStream(uri)?.use { input->
                val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(16384)
                while(true) { val n=input.read(buf); if(n<0)break; if(out.size()+n>cap) return@use null; out.write(buf,0,n) }
                out.toByteArray().takeIf { it.isNotEmpty() }
            } }.getOrNull() } ?: return null
            val hash=digest(bytes)
            val want=app.link.confirmed(Frame(if(kindOfFile=="ringtone")"ringtone.file" else "blob.offer",obj("hash" to hash,"size" to bytes.size,"kind" to kindOfFile)),5000)
            if(want) { check(valid() && app.link.blob(bytes)); emit(Frame("blob.commit",obj("hash" to hash))) }
            else emit(Frame("blob.check",obj("hash" to hash)))
            return hash
        }
        val sourceAndRows=withContext(Dispatchers.IO) { when(kind) {
            "contacts"->"android" to contacts.rows(::asset)
            "history"->history.rows()
            "ringtone"->"android" to tones.rows(::asset)
            else->error("Unsupported source")
        } }
        if(!valid()) return@withLock false
        val (source,rows)=sourceAndRows
        val previous=if(full) null else baseline[kind]
        val changed=rows.values.filter { previous?.get(it.s("id"))!=it }
        val removed=(previous.orEmpty().keys-rows.keys).toList()
        val tx=java.util.UUID.randomUUID().toString()
        val type=if(kind=="ringtone") { if(previous==null)"ringtone.metadata" else "ringtone.changed" }
            else if(previous==null)"$kind.snapshot" else "$kind.updated"
        emit(Frame(type,obj("tx" to tx,"stage" to "begin","full" to (previous==null),"source" to source)))
        for(batch in changed.chunked(25)) emit(Frame(type,obj("tx" to tx,"stage" to "rows","rows" to JsonArray(batch))))
        for(batch in removed.chunked(100)) emit(Frame(if(kind=="contacts")"contacts.deleted" else type,obj("tx" to tx,"stage" to "delete","ids" to ids(batch))))
        emit(Frame(type,obj("tx" to tx,"stage" to "commit")))
        baseline[kind]=rows; true
    }
}
