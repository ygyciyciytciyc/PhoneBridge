package dev.localworkbench.phonebridge

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

@Serializable data class ShareContact(val key: String, val name: String)
enum class ContactSaveChoice(val label: String) {
    ALWAYS("Always"),
    ONCE("Only this time"),
    NEVER("Never"),
    HIDE("Don’t show again")
}

fun Prefs.withShareChoice(choice: ContactSaveChoice, peer: ShareContact): Prefs = when (choice) {
    ContactSaveChoice.ALWAYS -> copy(shareContacts = shareContacts.filterNot { it.key == peer.key } + peer)
    ContactSaveChoice.ONCE -> this
    ContactSaveChoice.NEVER -> copy(neverSave = neverSave + digest(peer.key.toByteArray()))
    ContactSaveChoice.HIDE -> copy(hideSavePrompt = true)
}

@Serializable data class FileMeta(val name: String, val size: Long, val mime: String, val hash: String = "")
class ShareSource(val meta: FileMeta, val file: File?, private val reader: () -> InputStream) {
    internal var preparedHashNanos = 0L
        private set
    internal fun recordPreparation(nanos: Long) { preparedHashNanos = nanos }
    constructor(meta: FileMeta, file: File) : this(meta, file, file::inputStream)
    fun open(offset: Long = 0): InputStream {
        require(offset in 0..meta.size)
        val stream = reader()
        try {
            var left = offset
            while (left > 0) {
                val skipped = stream.skip(left)
                if (skipped > 0) left -= skipped
                else if (stream.read() >= 0) left-- else throw java.io.EOFException("Source file changed")
            }
            return stream
        } catch (e: Throwable) { stream.close(); throw e }
    }
}
@Serializable data class ShareGrant(val id: String, val ssid: String, val psk: String, val token: String,
    val pin: String, val port: Int = 43891, val version:Int = 1, val bands:Int=0) {
    fun check() {
        require(UUID.fromString(id).toString()==id && ssid.matches(Regex("DIRECT-[A-Za-z0-9]{2}-PB[A-F0-9]{8}")))
        require(psk.matches(Regex("[A-Za-z0-9_-]{20,63}")) && listOf(token,pin).all { it.matches(Regex("[A-Za-z0-9_-]{43}")) } && port==43891)
    }
}
const val SHARE_MAX_BYTES = 1L shl 40
const val SHARE_DEFAULT_FILES = 256
const val SHARE_MAX_FILES = 2048
const val LEGACY_FILE_LIMIT = 32
const val MANIFEST_BYTES = 4 * 1024 * 1024
const val CURSOR_BYTES = SHARE_MAX_FILES * 48 + 64
internal fun validStageIndex(name:String):Boolean {
    val n=name.toIntOrNull() ?: return false
    return n in 0 until SHARE_MAX_FILES && n.toString()==name
}
class FileCountExceeded(count:Int, limit:Int, receiver:Boolean=false) : IllegalArgumentException(
    if(receiver) "The receiver allows $limit files per transfer. You selected $count. Raise its file limit or send fewer files."
    else "You selected $count files. The limit is $limit. Change Files per transfer in Sharing settings or select fewer files.")
fun checkFileCount(count:Int, limit:Int, receiver:Boolean=false) {
    require(limit in 1..SHARE_MAX_FILES && count >= 0)
    if(count > limit) throw FileCountExceeded(count,limit,receiver)
}
fun receiverFileLimit(reply:String):Int? = if(reply.startsWith("limit/"))
    reply.removePrefix("limit/").toIntOrNull()?.takeIf { it in 1..SHARE_MAX_FILES } else null
fun cleanShareName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
    .replace(Regex("[\\p{Cntrl}\\p{Cf}<>:\"|?*]"), "_").trim().trim('.').take(100).ifBlank { "Shared file" }
fun ByteArray.hexShare() = joinToString("") { "%02x".format(it) }
fun checkManifest(files: List<FileMeta>, limit:Int = SHARE_MAX_FILES) {
    checkFileCount(files.size,limit)
    require(files.isNotEmpty() && files.all { it.size in 0..SHARE_MAX_BYTES && it.name.isNotBlank() && it.name.length<=256 && it.mime.length<=128 })
    require(files.sumOf { it.size } <= SHARE_MAX_BYTES)
}
suspend fun stageShares(ctx: Context, uris: List<Uri>, text: String?, dir: File, direct: Boolean = false, reserveBytes:Long = 0): List<ShareSource> {
    checkFileCount(uris.size,(ctx.applicationContext as? SharingApplication)?.loadedPrefs()?.fileLimit ?: SHARE_DEFAULT_FILES)
    if (!direct) require(dir.mkdirs())
    val resolver=ctx.contentResolver
    var total=0L
    fun metadata(uri: Uri): Pair<String,String> {
        require(uri.scheme=="content")
        val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) it.getString(0) else null
        }
        return cleanShareName(name ?: "Shared file") to (resolver.getType(uri) ?: "application/octet-stream")
    }
    suspend fun stage(index:Int,name:String,mime:String,reader:()->InputStream): ShareSource {
        val file=File(dir,index.toString())
        val hash=MessageDigest.getInstance("SHA-256")
        var size=0L
        var writable=0L
        var hashNanos=0L
        reader().use { stream -> (if(direct) null else file.outputStream()).use { out ->
            val buf=ByteArray(128*1024)
            while(true) {
                currentCoroutineContext().ensureActive()
                val n=stream.read(buf); if(n<0)break
                total+=n; require(total<=SHARE_MAX_BYTES) { "Selection exceeds 1 TiB" }
                if(out!=null && reserveBytes>0){
                    if(writable<n)writable=minOf(4*MIB,android.os.StatFs(dir.path).availableBytes-reserveBytes)
                    check(writable>=n){"More storage is needed to queue these files"}
                    writable-=n
                }
                size+=n;out?.write(buf,0,n)
                val start=System.nanoTime()
                hash.update(buf,0,n)
                hashNanos+=System.nanoTime()-start
            }
        } }
        val meta=FileMeta(name,size,mime.take(128),hash.digest().hexShare())
        return (if(direct) ShareSource(meta,null,reader) else ShareSource(meta,file)).also { it.recordPreparation(hashNanos) }
    }
    return try {
        if(uris.isEmpty()) {
            require(!text.isNullOrEmpty())
            listOf(stage(0,"Shared text.txt","text/plain"){text.byteInputStream()})
        } else uris.mapIndexed { index,uri ->
            val (name,mime)=metadata(uri)
            stage(index,name,mime){requireNotNull(resolver.openInputStream(uri))}
        }
    } catch (e:Throwable) { dir.deleteRecursively(); throw e }
}
