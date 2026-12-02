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
data class ShareSource(val meta: FileMeta, val file: File)
@Serializable data class ShareGrant(val id: String, val ssid: String, val psk: String, val token: String,
    val pin: String, val port: Int = 43891) {
    fun check() {
        require(UUID.fromString(id).toString()==id && ssid.matches(Regex("DIRECT-[A-Za-z0-9]{2}-PB[A-F0-9]{8}")))
        require(psk.matches(Regex("[A-Za-z0-9_-]{20,63}")) && listOf(token,pin).all { it.matches(Regex("[A-Za-z0-9_-]{43}")) } && port==43891)
    }
}
const val SHARE_MAX_BYTES = 8L * 1024 * 1024 * 1024
const val SHARE_MAX_FILES = 32
fun cleanShareName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
    .replace(Regex("[\\p{Cntrl}\\p{Cf}<>:\"|?*]"), "_").trim().trim('.').take(100).ifBlank { "Shared file" }
fun ByteArray.hexShare() = joinToString("") { "%02x".format(it) }
fun checkManifest(files: List<FileMeta>) {
    require(files.size in 1..SHARE_MAX_FILES && files.all { it.size in 0..SHARE_MAX_BYTES && it.name.isNotBlank() && it.name.length<=256 && it.mime.length<=128 })
    require(files.sumOf { it.size } <= SHARE_MAX_BYTES)
}
suspend fun stageShares(ctx: Context, uris: List<Uri>, text: String?, dir: File): List<ShareSource> {
    require(uris.size<=SHARE_MAX_FILES)
    require(dir.mkdirs())
    val resolver=ctx.contentResolver
    var total=0L
    fun metadata(uri: Uri): Pair<String,String> {
        require(uri.scheme=="content")
        val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) it.getString(0) else null
        }
        return cleanShareName(name ?: "Shared file") to (resolver.getType(uri) ?: "application/octet-stream")
    }
    suspend fun stage(index:Int,name:String,mime:String,input:InputStream): ShareSource {
        val file=File(dir,index.toString())
        val hash=MessageDigest.getInstance("SHA-256")
        input.use { stream -> file.outputStream().use { out ->
            val buf=ByteArray(128*1024)
            while(true) {
                currentCoroutineContext().ensureActive()
                val n=stream.read(buf); if(n<0)break
                total+=n; require(total<=SHARE_MAX_BYTES) { "Selection exceeds 8 GiB" }
                out.write(buf,0,n); hash.update(buf,0,n)
            }
        } }
        return ShareSource(FileMeta(name,file.length(),mime.take(128),hash.digest().hexShare()),file)
    }
    return try {
        if(uris.isEmpty()) {
            require(!text.isNullOrEmpty())
            listOf(stage(0,"Shared text.txt","text/plain",text.byteInputStream()))
        } else uris.mapIndexed { index,uri ->
            val (name,mime)=metadata(uri)
            stage(index,name,mime,requireNotNull(resolver.openInputStream(uri)))
        }
    } catch (e:Throwable) { dir.deleteRecursively(); throw e }
}

/** MediaStore hides pending files and allocates non-overwriting names in Downloads. */
class ShareDownloads(private val ctx: Context, val files: List<FileMeta>) : AutoCloseable {
    private val resolver=ctx.contentResolver
    private val rows=mutableListOf<Uri>()
    private var stream:OutputStream?=null
    private var sha=MessageDigest.getInstance("SHA-256")
    private var published=false
    var index=0; private set
    var offset=0L; private set
    init { checkManifest(files) }
    private fun open():OutputStream {
        stream?.let { return it }
        val file=files[index]
        val uri=requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,cleanShareName(file.name))
            put(MediaStore.MediaColumns.MIME_TYPE,file.mime.takeIf { it.matches(Regex("[\\w.+-]+/[\\w.+-]+")) } ?: "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/PhoneBridge")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        rows+=uri
        return requireNotNull(resolver.openOutputStream(uri)).also { stream=it }
    }
    fun write(data:ByteArray,count:Int=data.size) {
        require(index<files.size && count in 0..data.size && offset+count<=files[index].size)
        open().write(data,0,count); sha.update(data,0,count); offset+=count
    }
    fun finish(hash:String) {
        require(index<files.size && offset==files[index].size && hash.matches(Regex("[0-9a-f]{64}")))
        open().close(); stream=null
        require(sha.digest().hexShare()==hash) { "File checksum mismatch" }
        sha=MessageDigest.getInstance("SHA-256"); index++; offset=0
    }
    fun commit() {
        require(index==files.size && !published)
        val operations=ArrayList(rows.map { uri -> android.content.ContentProviderOperation.newUpdate(uri)
            .withValue(MediaStore.MediaColumns.IS_PENDING,0).withExpectedCount(1).build() })
        resolver.applyBatch(MediaStore.AUTHORITY,operations)
        published=true
    }
    override fun close() {
        runCatching { stream?.close() }
        if(!published) rows.forEach { runCatching { resolver.delete(it,null,null) } }
    }
}
