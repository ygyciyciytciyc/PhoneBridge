package dev.localworkbench.phonebridge

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Documents
import android.system.ErrnoException
import android.system.OsConstants.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.FileNotFoundException
import java.util.UUID

data class FolderGrant(val id: String, val peer: String, val pin: String, val tree: Uri, val name: String, val edit: Boolean)
class FolderError(val number: Int) : Exception()
internal fun requireFolder(condition: Boolean, errno: Int) { if (!condition) throw FolderError(errno) }

class DesktopFolder(private val app: SharingApplication) {
    private val saved = app.getSharedPreferences("desktop-folder", Context.MODE_PRIVATE)
    private val resolver get() = app.contentResolver
    private val mutex = Mutex()
    private var files: TreeFiles? = null
    @Volatile private var epoch = 0L
    private var selection = 0L
    private var pending = 0
    val grant = MutableStateFlow(saved.getString("id", null)?.let {
        FolderGrant(it, saved.getString("peer", "")!!, saved.getString("pin", "")!!,
            Uri.parse(saved.getString("tree", "")), saved.getString("name", "")!!, saved.getBoolean("edit", false))
    })

    private fun rights(g: FolderGrant) = resolver.persistedUriPermissions.firstOrNull { it.uri == g.tree }
    private fun advertised(): JsonObject {
        val g = grant.value ?: return obj()
        val pc = app.prefs.value.peers.find { it.id == app.link.peerId }
        if (pc?.id != g.peer || pc.pin != g.pin) return obj()
        val permission = rights(g) ?: return obj()
        return if (!permission.isReadPermission) obj() else obj("grant" to g.id, "source" to digest(g.tree.toString().toByteArray()), "name" to g.name,
            "edit" to (g.edit && permission.isWritePermission))
    }
    fun announce() { if (app.link.authenticated) app.link.send(Frame("fs.export", advertised())) }

    // Only the handset picker can create a grant. The chooser captures the paired identity before launch.
    fun select(pc: Peer, uri: Uri, flags: Int, editing: Boolean) {
        val request = ++selection
        app.scope.launch {
            if (request != selection) return@launch
            runCatching {
                val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
                val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                require(Documents.isTreeUri(uri) && flags and read != 0 && (!editing || flags and write != 0))
                require(app.prefs.value.peers.any { it.id == pc.id && it.pin == pc.pin })
                val modes = read or (if (editing) write else 0)
                val root = Documents.buildDocumentUriUsingTree(uri, Documents.getTreeDocumentId(uri))
                val name = withContext(Dispatchers.IO) {
                    resolver.query(root, arrayOf(Documents.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                        check(it.moveToFirst()); it.getString(0)
                    } ?: error("Folder unavailable")
                }
                if (request != selection) return@launch
                require(app.prefs.value.peers.any { it.id == pc.id && it.pin == pc.pin })
                val old = grant.value
                resolver.takePersistableUriPermission(uri, modes)
                try {
                    val g = FolderGrant(UUID.randomUUID().toString(), pc.id, pc.pin, uri, name, editing)
                    saved.edit().putString("id", g.id).putString("peer", g.peer).putString("pin", g.pin)
                        .putString("tree", uri.toString()).putString("name", name).putBoolean("edit", editing).apply()
                    grant.value = g
                    disconnected()
                    announce()
                    if (old != null) releaseUnused(old.tree)
                } catch (e: Exception) { releaseUnused(uri); throw e }
            }.onFailure { app.notice.value = "Android could not grant access to this folder." }
        }
    }
    private fun releaseUnused(uri: Uri) {
        val permission = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return
        val p = app.prefs.value
        val current = grant.value?.takeIf { it.tree == uri }
        val otherReader = uri.toString() == p.syncTree
        val otherWriter = uri.toString() in p.fileRoutes.values
        val read = if (permission.isReadPermission && current == null && !otherReader && !otherWriter) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0
        val write = if (permission.isWritePermission && current?.edit != true && !otherWriter) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        if (read or write != 0) runCatching { resolver.releasePersistableUriPermission(uri, read or write) }
    }
    fun stop() {
        selection++
        val g = grant.value ?: return
        grant.value = null
        saved.edit().clear().apply()
        disconnected()
        announce()
        releaseUnused(g.tree)
    }
    fun disconnected() {
        val next = ++epoch
        app.scope.launch(Dispatchers.IO) { mutex.withLock { if (epoch == next && files?.session != next) { files?.close(); files = null } } }
    }
    fun request(p: JsonObject, peer: String, gen: Int) {
        val ref = p.s("ref")
        if (ref.length != 36) return
        fun reply(result: JsonObject) {
            if (app.link.current(peer, gen)) app.link.send(Frame("fs.result", JsonObject(result + ("ref" to JsonPrimitive(ref)))))
        }
        if (pending >= 16) { reply(obj("errno" to EBUSY)); return }
        val session = epoch
        pending++
        app.scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { mutex.withLock {
                    val g = grant.value
                    requireFolder(app.link.current(peer, gen) && session == epoch, ESTALE)
                    requireFolder(g != null && g.id == p.s("grant") && g.peer == peer &&
                        app.prefs.value.peers.any { it.id == peer && it.pin == g.pin }, EACCES)
                    val permission = rights(g!!) ?: throw FolderError(EACCES)
                    requireFolder(permission.isReadPermission, EACCES)
                    val tree = files?.takeIf { it.session == session } ?: run {
                        files?.close()
                        TreeFiles(resolver, g.tree, session).also { files = it }
                    }
                    tree.execute(p, g.edit && permission.isWritePermission)
                } }
                reply(if (session == epoch && grant.value?.id == p.s("grant")) result else obj("errno" to ESTALE))
            } catch (e: Exception) {
                val errno = when (e) {
                    is FolderError -> e.number
                    is ErrnoException -> e.errno
                    is SecurityException -> EACCES
                    is FileNotFoundException -> ENOENT
                    is UnsupportedOperationException -> EOPNOTSUPP
                    is IllegalArgumentException -> EINVAL
                    else -> EIO
                }
                reply(obj("errno" to errno))
                if (errno == EACCES) announce()
            } finally { pending-- }
        }
    }
}
