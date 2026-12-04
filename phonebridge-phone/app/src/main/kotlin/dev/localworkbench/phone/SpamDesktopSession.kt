package dev.localworkbench.phone

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/** One bounded, uncommitted import per signed Companion session. Called on an IO dispatcher. */
internal class SpamDesktopSession(private val spam: SpamProtection) {
    private data class Upload(val id: String, val name: String, val size: Int, val bytes: ByteArrayOutputStream)
    private var upload: Upload? = null
    @Volatile var active = true
        private set
    fun close() { active = false }
    @Synchronized fun execute(type: String, p: JSONObject, withinDeadline: () -> Boolean): String? {
        check(active && withinDeadline()) { "Spam request expired" }
        when (type) {
            "spam.get" -> Unit
            "spam.option" -> spam.setOption(p.getString("key"), p.get("value"))
            "spam.rule" -> spam.changeRule(p.getString("kind"), p.getString("value"), p.get("add") as? Boolean ?: error("Choose add or remove"))
            "spam.removeSource" -> spam.removeSource(p.getString("name"))
            "spam.check" -> return spam.assess(p.getString("number")).description()
            "spam.import.begin" -> {
                val id = p.getString("upload")
                require(UUID.fromString(id).toString() == id) { "Invalid import ID" }
                val name = p.getString("name")
                val size = p.getInt("size")
                require(size in 1..MAX_LIST_BYTES && name.length in 1..96 && name.none(Char::isISOControl)) { "Invalid list name or size (8 MiB maximum)" }
                upload = Upload(id, name, size, ByteArrayOutputStream())
            }
            "spam.import.chunk", "spam.import.commit", "spam.import.cancel" -> {
                val u = upload
                require(u != null && u.id == p.getString("upload")) { "Import session changed. Select the file again." }
                when (type) {
                    "spam.import.chunk" -> {
                        val b64 = p.getString("data")
                        require(b64.length in 1..65536) { "Invalid import chunk" }
                        val bytes = Base64.decode(b64, Base64.NO_WRAP)
                        require(bytes.isNotEmpty() && p.getInt("offset") == u.bytes.size() && u.bytes.size() + bytes.size <= u.size) { "Unexpected import offset" }
                        u.bytes.write(bytes)
                    }
                    "spam.import.commit" -> {
                        require(u.bytes.size() == u.size) { "Incomplete import" }
                        try { spam.import(u.name, u.bytes.toByteArray().inputStream()) { active && withinDeadline() } }
                        finally { upload = null }
                    }
                    else -> upload = null
                }
            }
            else -> error("Unknown spam command")
        }
        return null
    }
}
