package dev.localworkbench.phonebridge

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import android.system.Os
import android.system.OsConstants.*
import android.util.Base64
import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.UUID

/** Operations are serialized by DesktopFolder. Document IDs never come from the network. */
class TreeFiles(private val resolver: ContentResolver, private val tree: Uri, val session: Long) {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
    private data class Node(val id: String, val name: String, val dir: Boolean, val size: Long, val modified: Long, val flags: Int) {
        fun has(flag: Int) = flags and flag != 0
        fun stat(edit: Boolean) = obj("dir" to dir, "size" to size, "mtime" to modified,
            "write" to (edit && has(if (dir) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE)))
    }
    private data class Handle(val fd: ParcelFileDescriptor, val uri: Uri, val read: Boolean, val write: Boolean)
    private val handles = mutableMapOf<Long, Handle>()
    private val random = SecureRandom()
    private val rootId = Documents.getTreeDocumentId(tree)
    private val block = 64 * 1024
    fun close() { handles.values.forEach { runCatching { it.fd.close() } }; handles.clear() }
    private fun uri(id: String) = Documents.buildDocumentUriUsingTree(tree, id)
    private fun row(c: Cursor) = Node(c.getString(0), c.getString(1), c.getString(2) == Document.MIME_TYPE_DIR,
        c.getLong(3).coerceAtLeast(0), c.getLong(4).coerceAtLeast(0), c.getInt(5))
    private fun node(u: Uri) = resolver.query(u, columns, null, null, null)?.use {
        if (it.moveToFirst()) row(it) else null
    } ?: throw FolderError(ENOENT)
    private fun children(n: Node): Cursor {
        requireFolder(n.dir, ENOTDIR)
        return resolver.query(Documents.buildChildDocumentsUriUsingTree(tree, n.id), columns, null, null, null)
            ?: throw FolderError(EIO)
    }
    private fun find(parent: Node, name: String): Node? = children(parent).use { c ->
        var match: Node? = null
        while (c.moveToNext()) if (c.getString(1) == name) {
            requireFolder(match == null, EOPNOTSUPP)
            match = row(c)
        }
        match
    }
    private fun validName(name: String) = name.isNotEmpty() && name != "." && name != ".." &&
        '/' !in name && '\u0000' !in name && name.toByteArray().size <= 255
    private fun parts(path: String): List<String> {
        requireFolder(path.startsWith('/') && path.toByteArray().size <= 4096, EINVAL)
        return if (path == "/") emptyList() else path.substring(1).split('/').also { requireFolder(it.all(::validName), EINVAL) }
    }
    private fun resolve(names: List<String>) = names.fold(node(uri(rootId))) { parent, name ->
        find(parent, name) ?: throw FolderError(ENOENT)
    }
    private fun parent(names: List<String>): Node {
        requireFolder(names.isNotEmpty(), EBUSY)
        return resolve(names.dropLast(1))
    }
    private fun create(parent: Node, name: String, dir: Boolean): Node {
        requireFolder(find(parent, name) == null, EEXIST)
        requireFolder(parent.has(Document.FLAG_DIR_SUPPORTS_CREATE), EACCES)
        val type = if (dir) Document.MIME_TYPE_DIR else "application/octet-stream"
        val made = Documents.createDocument(resolver, uri(parent.id), type, name) ?: throw FolderError(EIO)
        val n = node(made)
        if (n.name != name) { Documents.deleteDocument(resolver, made); throw FolderError(EEXIST) }
        return n
    }
    private fun open(n: Node, read: Boolean, write: Boolean, truncate: Boolean): JsonObject {
        requireFolder(!n.dir, EISDIR)
        requireFolder(read || write, EINVAL)
        requireFolder(!write || n.has(Document.FLAG_SUPPORTS_WRITE), EACCES)
        requireFolder(handles.size < 256, EMFILE)
        val u = uri(n.id)
        // SAF "w" may truncate. Use "rw" for an existing writable file and apply O_TRUNC explicitly.
        val fd = resolver.openFileDescriptor(u, if (write) "rw" else "r") ?: throw FolderError(EIO)
        try {
            if (truncate) { requireFolder(write, EACCES); Os.ftruncate(fd.fileDescriptor, 0) }
            var id: Long
            do { id = random.nextLong().ushr(12) + 1 } while (id in handles)
            handles[id] = Handle(fd, u, read, write)
            return obj("handle" to id)
        } catch (e: Exception) { fd.close(); throw e }
    }
    private fun handle(p: JsonObject): Handle {
        val h = handles[p.l("handle")] ?: throw FolderError(ESTALE)
        // Make the provider enforce continued membership in the granted tree, including for open descriptors.
        node(h.uri)
        return h
    }
    private fun offset(p: JsonObject) = (p["offset"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
        ?: throw FolderError(EINVAL)
    private fun version(h: Handle): String {
        val s = Os.fstat(h.fd.fileDescriptor)
        if (!S_ISREG(s.st_mode) || s.st_ino == 0L || s.st_mtim.tv_sec == 0L) return ""
        return listOf(s.st_dev, s.st_ino, s.st_size, s.st_mtim.tv_sec, s.st_mtim.tv_nsec,
            s.st_ctim.tv_sec, s.st_ctim.tv_nsec).joinToString("-")
    }
    private fun renamed(u: Uri, name: String): Uri {
        val oldName = node(u).name
        val result = Documents.renameDocument(resolver, u, name) ?: throw FolderError(EIO)
        if (node(result).name != name) {
            Documents.renameDocument(resolver, result, oldName)
            throw FolderError(EEXIST)
        }
        return result
    }
    private fun scratch() = ".phonebridge-" + UUID.randomUUID()
    private fun rename(from: List<String>, to: List<String>, noReplace: Boolean) {
        val srcParent = parent(from)
        val dstParent = parent(to)
        val src = find(srcParent, from.last()) ?: throw FolderError(ENOENT)
        val dst = find(dstParent, to.last())
        requireFolder(!noReplace || dst == null, EEXIST)
        if (from == to) return
        requireFolder(!src.dir || to.take(from.size) != from, EINVAL)
        val crossing = srcParent.id != dstParent.id
        if (crossing) requireFolder(src.has(Document.FLAG_SUPPORTS_MOVE), EXDEV)
        if (dst != null) {
            requireFolder(src.dir == dst.dir, if (dst.dir) EISDIR else ENOTDIR)
            requireFolder(!dst.dir || children(dst).use { !it.moveToFirst() }, ENOTEMPTY)
            requireFolder(dst.has(Document.FLAG_SUPPORTS_RENAME) && dst.has(Document.FLAG_SUPPORTS_DELETE), EACCES)
        }
        // SAF has no replace primitive. Keep the old contents until the replacement has its final name.
        val backup = dst?.let { renamed(uri(it.id), scratch()) }
        var working = uri(src.id)
        var moved = false
        var staged = false
        try {
            if (crossing) {
                if (src.name != to.last()) { working = renamed(working, scratch()); staged = true }
                working = Documents.moveDocument(resolver, working, uri(srcParent.id), uri(dstParent.id)) ?: throw FolderError(EXDEV)
                moved = true
            }
            if (!crossing || staged) working = renamed(working, to.last())
            requireFolder(node(working).name == to.last(), EIO)
            if (backup != null && !Documents.deleteDocument(resolver, backup)) throw FolderError(EIO)
        } catch (e: Exception) {
            runCatching {
                if (moved) working = Documents.moveDocument(resolver, working, uri(dstParent.id), uri(srcParent.id)) ?: throw FolderError(EIO)
                if (node(working).name != src.name) renamed(working, src.name)
            }
            if (backup != null) runCatching { renamed(backup, to.last()) }
            throw e
        }
    }

    fun execute(p: JsonObject, edit: Boolean): JsonObject {
        val op = p.s("op")
        if (op in setOf("create", "mkdir", "rename", "unlink", "rmdir", "write", "truncate") ||
            (op == "open" && (p.b("write") || p.b("truncate")))) requireFolder(edit, EROFS)
        fun path() = parts(p.s("path"))
        when (op) {
            "space" -> {
                val s = handles.values.firstOrNull()?.let { Os.fstatvfs(it.fd.fileDescriptor) }
                    ?: runCatching { resolver.openFileDescriptor(uri(rootId), "r")?.use { Os.fstatvfs(it.fileDescriptor) } }.getOrNull()
                    ?: throw FolderError(EOPNOTSUPP)
                return obj("block" to s.f_frsize, "blocks" to s.f_blocks, "free" to s.f_bfree, "available" to s.f_bavail)
            }
            "stat" -> return resolve(path()).stat(edit)
            "list" -> {
                val start = p.l("start")
                requireFolder(start in 0..Int.MAX_VALUE.toLong(), EINVAL)
                return children(resolve(path())).use { c ->
                    val names = mutableListOf<String>()
                    val cookies = mutableListOf<JsonPrimitive>()
                    var pos = start.toInt()
                    while (names.size < 96 && c.moveToPosition(pos)) {
                        val name = c.getString(1)
                        if (validName(name)) { names += name; cookies += JsonPrimitive(pos + 1) }
                        pos++
                    }
                    obj("names" to ids(names), "cookies" to JsonArray(cookies), "next" to if (pos < c.count) pos else -1)
                }
            }
            "mkdir", "create" -> {
                val names = path()
                val n = create(parent(names), names.last(), op == "mkdir")
                if (op == "create") try { return open(n, p.b("read"), p.b("write"), false) }
                    catch (e: Exception) { Documents.deleteDocument(resolver, uri(n.id)); throw e }
            }
            "open" -> return open(resolve(path()), p.b("read"), p.b("write"), p.b("truncate"))
            "close" -> handles.remove(p.l("handle"))?.fd?.close()
            "read" -> {
                val h = handle(p)
                requireFolder(h.read, EBADF)
                val size = p.l("length")
                requireFolder(size in 0..block.toLong(), EINVAL)
                val pos = offset(p)
                val v = version(h)
                if (v.isNotEmpty() && v == p.s("version")) return obj("unchanged" to true)
                val data = ByteArray(size.toInt())
                val count = Os.pread(h.fd.fileDescriptor, data, 0, data.size, pos)
                return obj("data" to Base64.encodeToString(data, 0, count, Base64.NO_WRAP),
                    "version" to if (v == version(h)) v else "")
            }
            "write" -> {
                val h = handle(p)
                requireFolder(h.write, EBADF)
                requireFolder(p.s("data").length <= (block + 2) / 3 * 4, EINVAL)
                val data = Base64.decode(p.s("data"), Base64.NO_WRAP)
                requireFolder(data.size <= block, EINVAL)
                return obj("count" to Os.pwrite(h.fd.fileDescriptor, data, 0, data.size, offset(p)))
            }
            "truncate" -> {
                val size = offset(p)
                if (p.l("handle") != 0L) {
                    val h = handle(p); requireFolder(h.write, EBADF); Os.ftruncate(h.fd.fileDescriptor, size)
                } else {
                    val n = resolve(path()); requireFolder(!n.dir && n.has(Document.FLAG_SUPPORTS_WRITE), EACCES)
                    val fd = resolver.openFileDescriptor(uri(n.id), "rw") ?: throw FolderError(EIO)
                    fd.use { Os.ftruncate(it.fileDescriptor, size) }
                }
            }
            "fsync" -> { val h = handle(p); if (h.write) Os.fsync(h.fd.fileDescriptor) }
            "unlink", "rmdir" -> {
                val names = path()
                requireFolder(names.isNotEmpty(), EBUSY)
                val n = resolve(names)
                requireFolder(n.dir == (op == "rmdir"), if (n.dir) EISDIR else ENOTDIR)
                if (n.dir) requireFolder(children(n).use { !it.moveToFirst() }, ENOTEMPTY)
                requireFolder(n.has(Document.FLAG_SUPPORTS_DELETE), EACCES)
                requireFolder(Documents.deleteDocument(resolver, uri(n.id)), EIO)
            }
            "rename" -> rename(path(), parts(p.s("to")), p.b("noReplace"))
            else -> throw FolderError(EOPNOTSUPP)
        }
        return obj()
    }
}
