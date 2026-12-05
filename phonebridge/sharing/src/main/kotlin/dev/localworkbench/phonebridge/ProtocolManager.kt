package dev.localworkbench.phonebridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

val wire = Json { ignoreUnknownKeys = true; encodeDefaults = true }
fun obj(vararg values: Pair<String, Any?>): JsonObject = buildJsonObject {
    values.forEach { (key, value) ->
        when (value) {
            null -> Unit
            is JsonElement -> put(key, value)
            is Boolean -> put(key, value)
            is Number -> put(key, value)
            is String -> put(key, value)
            else -> error("Invalid protocol field")
        }
    }
}
fun JsonObject.s(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()
fun JsonObject.b(k: String) = (get(k) as? JsonPrimitive)?.booleanOrNull == true
fun JsonObject.l(k: String) = (get(k) as? JsonPrimitive)?.longOrNull ?: 0L
fun ids(items: Collection<String>) = JsonArray(items.map(::JsonPrimitive))

@Serializable
data class Frame(val type: String, val payload: JsonObject = JsonObject(emptyMap()),
    val v: Int = 1, val id: String = UUID.randomUUID().toString(),
    val ts: Long = System.currentTimeMillis(), val ack: Boolean = false)

object ProtocolManager {
    const val TTL = 30_000L
    const val BLOB_MAX = 12 * 1024 * 1024
    fun decode(raw: String, now: Long = System.currentTimeMillis(), authenticated:Boolean=false): Frame {
        require(raw.length <= if(authenticated) MANIFEST_BYTES+4096 else 512_000)
        // Defaults are for outbound construction. Every inbound message must carry its own identity.
        val header = wire.parseToJsonElement(raw).jsonObject
        require(raw.length <= 512_000 || header.s("type")=="share.begin" || authenticated && header.s("type")=="clipboard.receive" && raw.length<=ClipboardContent.MAX_WIRE)
        require(listOf("v","id","ts","type","payload").all(header::containsKey))
        val f = wire.decodeFromJsonElement<Frame>(header)
        require(f.v == 1 && f.id.length == 36 && UUID.fromString(f.id).toString() == f.id)
        require(f.ts in (now - TTL)..(now + TTL) && f.type.matches(Regex("[a-z][a-zA-Z0-9.]{1,63}")))
        return f
    }
    fun reply(to: Frame, ok: Boolean, reason: String = if (ok) "accepted" else "unavailable") =
        Frame("ack", obj("ref" to to.id, "ok" to ok, "reason" to reason))
}

@Serializable enum class Route { DISCONNECTED, CONNECTED, NEARBY, DESKTOP_READY, DESKTOP_UNAVAILABLE, DESKTOP_EXCLUSIVE, PHONE_FALLBACK }
@Serializable data class DesktopStatus(val shareName:String="",val fileBands:Int=0, val clipboardAllowed:Boolean=false,val clipboardRich:Boolean=false, val awake: Boolean = false, val unlocked: Boolean = false,
    val notifications: Boolean = false, val mirrorNotifications: Boolean = true, val input: Boolean = false, val output: Boolean = false,
    val capabilities: List<String> = emptyList(), val hfp: Boolean = false,
    val voiceActive: Boolean = false, val voiceEndpointName: String = "", val maxFiles:Int=LEGACY_FILE_LIMIT)

object PresenceManager {
    fun direct(authenticated: Boolean, heartbeatAge: Long?): Route =
        if (authenticated && heartbeatAge != null && heartbeatAge in 0..15_000) Route.CONNECTED else Route.DISCONNECTED

}
