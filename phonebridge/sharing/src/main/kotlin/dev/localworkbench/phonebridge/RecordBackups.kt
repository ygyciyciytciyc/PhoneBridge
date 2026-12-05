package dev.localworkbench.phonebridge

import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/** Session-bound transfers keep binder calls and authenticated frames independent of collection size. */
class RecordBackups(private val app: SharingApplication) {
    private val lock=Mutex()
    private val phoneUri=Uri.parse("content://dev.localworkbench.phone.backuprecords")
    private val localKinds=listOf("contact-card","transfer-policy","pinned-clipboard")
    private val phoneKinds=listOf("journal","screening-rules","speed-dial","sms-drafts")
    private data class Stage(val file:File, val peer:String, val gen:Int, val kind:String, val writing:Boolean,
                             val size:Long, val hash:String, var touched:Long=SystemClock.elapsedRealtime())
    private val stages=mutableMapOf<String,Stage>()
    private val directory by lazy { File(app.cacheDir,"record-backups").apply { mkdirs(); listFiles()?.forEach { it.delete() } } }
    private fun hasPhone():Boolean {
        val pm=app.packageManager
        val owner=pm.resolveContentProvider(phoneUri.authority!!,0)?.packageName
        return owner=="dev.localworkbench.phone" && pm.checkSignatures(app.packageName,owner)==PackageManager.SIGNATURE_MATCH
    }
    fun capability(restore:Boolean=false):Boolean {
        val prefs=app.prefs.value
        val peer=prefs.peers.firstOrNull {it.id==app.link.peerId} ?:return false
        return prefs.recordBackupPeers[peer.id]==peer.pin && (!restore || prefs.recordRestorePeers[peer.id]==peer.pin)
    }
    fun disconnect() {
        app.scope.launch(Dispatchers.IO) { lock.withLock { cleanup() } }
    }
    private fun cleanup() {
        val now=SystemClock.elapsedRealtime()
        stages.entries.removeAll { (_,s)->
            val expired=!app.link.current(s.peer,s.gen) || !capability(s.writing) || now-s.touched>=120_000
            if(expired)s.file.delete()
            expired
        }
    }
    private fun allowed(peer:String,gen:Int,write:Boolean) {
        val prefs=app.prefs.value
        val pin=prefs.peers.firstOrNull { it.id==peer }?.pin
        check(app.link.current(peer,gen) && pin!=null && prefs.recordBackupPeers[peer]==pin &&
            (!write || prefs.recordRestorePeers[peer]==pin)) { "Enable record backup or restore for this desktop in Share." }
    }
    private fun sha(file:File):String {
        val md=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream -> val buffer=ByteArray(65536); while(true) {
            val n=stream.read(buffer); if(n<0) break; md.update(buffer,0,n)
        } }
        return b64(md.digest())
    }
    fun request(p:JsonObject,peer:String,gen:Int) {
        app.scope.launch {
            val answer=try {
                withContext(Dispatchers.IO) { lock.withLock { cleanup(); process(p,peer,gen) } }
            } catch(e:Exception) { obj("ok" to false,"error" to (e.message?.take(180) ?: "Record operation failed")) }
            if(app.link.current(peer,gen))app.link.send(Frame("backup.record.result",JsonObject(answer+("ref" to JsonPrimitive(p.s("ref"))))))
        }
    }
    private suspend fun process(p:JsonObject,peer:String,gen:Int):JsonObject {
        val op=p.s("action")
        val token=p.s("token")
        val stage=stages[token]?.takeIf { it.peer==peer && it.gen==gen }
        val writing=op in setOf("begin","write","commit") || stage?.writing==true
        allowed(peer,gen,writing)
        if(op=="list")return obj("ok" to true,"kinds" to ids(localKinds+if(hasPhone()) phoneKinds else emptyList()))
        if(op=="open" || op=="begin") {
            val kind=p.s("kind")
            require(kind in localKinds || kind in phoneKinds && hasPhone())
            require(stages.size<4)
            val newToken=UUID.randomUUID().toString()
            val file=File.createTempFile("stage-",".tmp",directory)
            try {
                val size:Long
                val hash:String
                if(writing) {
                    size=p.getValue("size").jsonPrimitive.long; hash=p.s("hash")
                    require(size in 1..LIMIT && hash.matches(Regex("[a-zA-Z0-9_-]{43}")))
                } else {
                    exchange(file,kind,false,peer,gen); size=file.length(); require(size in 1..LIMIT); hash=sha(file)
                }
                stages[newToken]=Stage(file,peer,gen,kind,writing,size,hash)
                app.scope.launch(Dispatchers.IO) {
                    do {
                        delay(120_000)
                        val open=lock.withLock {cleanup();newToken in stages}
                    } while(open)
                }
                return obj("ok" to true,"token" to newToken,"size" to size,"hash" to hash)
            } catch(e:Throwable) { file.delete();throw e }
        }
        val s=requireNotNull(stage) { "Record session expired" }
        s.touched=SystemClock.elapsedRealtime()
        when(op) {
            "read" -> {
                val offset=p.getValue("offset").jsonPrimitive.long
                require(!s.writing && offset in 0 until s.size)
                val chunk=ByteArray(minOf(CHUNK.toLong(),s.size-offset).toInt())
                RandomAccessFile(s.file,"r").use { it.seek(offset); it.readFully(chunk) }
                return obj("ok" to true,"data" to Base64.encodeToString(chunk,Base64.NO_WRAP))
            }
            "write" -> {
                val bytes=Base64.decode(p.s("data"),Base64.NO_WRAP)
                val offset=p.getValue("offset").jsonPrimitive.long
                require(s.writing && bytes.size in 1..CHUNK && offset==s.file.length() && offset+bytes.size<=s.size)
                s.file.appendBytes(bytes)
            }
            "commit" -> {
                require(s.writing && s.file.length()==s.size && sha(s.file)==s.hash)
                allowed(peer,gen,true)
                exchange(s.file,s.kind,true,peer,gen)
                stages.remove(token);s.file.delete()
            }
            "close" -> { stages.remove(token);s.file.delete() }
            else -> error("Unknown record operation")
        }
        return obj("ok" to true)
    }
    private suspend fun exchange(file:File,kind:String,restore:Boolean,peer:String,gen:Int) {
        if(kind in phoneKinds) {
            check(hasPhone()); allowed(peer,gen,restore)
            val mode=if(restore) ParcelFileDescriptor.MODE_READ_ONLY else ParcelFileDescriptor.MODE_WRITE_ONLY
            ParcelFileDescriptor.open(file,mode).use { fd ->
                val result=app.contentResolver.call(phoneUri,if(restore)"import" else "export",kind,Bundle().apply { putParcelable("file",fd) })
                check(result?.getBoolean("ok")==true) { "Phone record collection unavailable" }
            }
        } else if(restore) {
            require(file.length()<=if(kind=="pinned-clipboard")LIMIT else 65536L)
            val packet=wire.parseToJsonElement(file.readText()).jsonObject
            require(packet.l("format")==1L && packet.s("kind")==kind)
            val data=packet.getValue("data")
            if(kind=="pinned-clipboard"){
                allowed(peer,gen,true);app.clipboardHistory.restorePinned(data.jsonArray);return
            }
            app.settings.edit { prefs ->
                allowed(peer,gen,true)
                val pin=prefs.peers.firstOrNull { it.id==peer }?.pin
                require(pin!=null && prefs.recordRestorePeers[peer]==pin && prefs.recordBackupPeers[peer]==pin)
                if(kind=="contact-card") {
                    val card=wire.decodeFromJsonElement<ContactCard>(data)
                    require(card==ContactCard() || card.valid()); prefs.copy(personal=prefs.personal.copy(card=card))
                } else {
                    val policy=wire.decodeFromJsonElement<TransferPolicy>(data)
                    require(policy.valid()); prefs.copy(transferPolicy=policy)
                }
            }
        } else {
            val prefs=app.loadedPrefs()
            val data=when(kind){
                "contact-card" -> wire.encodeToJsonElement(prefs.personal.card)
                "pinned-clipboard" -> app.clipboardHistory.pinnedBackup()
                else -> wire.encodeToJsonElement(prefs.transferPolicy)
            }
            file.writeText(obj("format" to 1,"kind" to kind,"data" to data).toString())
        }
    }
    private companion object { const val LIMIT=32L*1024*1024; const val CHUNK=32768 }
}
