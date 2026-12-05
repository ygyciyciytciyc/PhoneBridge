package dev.localworkbench.phonebridge

import kotlinx.serialization.Serializable
import java.net.URI
import java.util.UUID

enum class PersonalMode(val title: String) {
    LOCATION("Live location"), PIN("Map pin"), CONTACT("Contact card"), CLIP("Clipboard"), SYNC("Clipboard sync");
    val setting get() = when (this) { PIN -> LOCATION; SYNC -> CLIP; else -> this }
}

@Serializable data class ContactCard(val name: String = "", val phone: String = "", val email: String = "", val note: String = "") {
    fun valid() = name.length <= 100 && phone.length <= 80 && email.length <= 200 && note.length <= 500 &&
        listOf(name, phone, email, note).any { it.isNotBlank() }
}

@Serializable data class PersonalPrefs(
    val location: Boolean = false, val contact: Boolean = false, val clipboard: Boolean = false,
    val locationLock: Boolean = false, val contactLock: Boolean = false, val clipboardLock: Boolean = false,
    val card: ContactCard = ContactCard(), val lastCard: ContactCard? = null, val lastPin:String = "",
    val lastSender:String = "", val clipboardPC:String = "",
    val clipboardBackground:Boolean = false, val clipboardMinutes:Int = 1440,
    val clipboardBlocked:Set<String> = emptySet()
) {
    fun enabled(mode: PersonalMode) = when (mode.setting) {
        PersonalMode.LOCATION -> location; PersonalMode.CONTACT -> contact; else -> clipboard
    }
    fun locked(mode: PersonalMode) = when (mode.setting) {
        PersonalMode.LOCATION -> locationLock; PersonalMode.CONTACT -> contactLock; else -> clipboardLock
    }
    fun switch(mode: PersonalMode, on: Boolean, lock: Boolean) = when (mode.setting) {
        PersonalMode.LOCATION -> if (lock) copy(locationLock=on) else copy(location=on)
        PersonalMode.CONTACT -> if (lock) copy(contactLock=on) else copy(contact=on)
        else -> if (lock) copy(clipboardLock=on) else copy(clipboard=on)
    }
}

object PersonalLimits {
    const val TEXT = 24 * 1024
    const val MAX_MINUTES = 24 * 60
    const val FRESH_MS = 30_000L
    fun clip(text: String) = text.isNotEmpty() && text.toByteArray().size <= TEXT
    fun id(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    fun minutes(value: Int) = value in 1..MAX_MINUTES
    fun point(lat: Double, lon: Double) = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
}

/** Monotonic time prevents wall-clock changes or an incoming heartbeat from extending permission. */
class LocationLease(private val clock:()->Long) {
    private var deadline=0L
    fun start(milliseconds:Long) { require(milliseconds in 1..PersonalLimits.MAX_MINUTES*60_000L);deadline=clock()+milliseconds }
    fun remaining():Long=(deadline-clock()).coerceAtLeast(0)
    fun limitTo(milliseconds:Long) { deadline=minOf(deadline,clock()+milliseconds.coerceIn(0,PersonalLimits.MAX_MINUTES*60_000L)) }
    fun revoke() { deadline=0L }
}

/** Preserve a shared place link without expanding it, loading a web page or resolving a shortened URL. */
object MapPin {
    private val url = Regex("""(?:https://|geo:)[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val google = Regex("""(?:www\.|maps\.)?google\.(?:com|[a-z]{2}|com\.[a-z]{2}|co\.[a-z]{2})""")
    fun from(text: String): String? = url.findAll(text.take(16_384)).map { it.value.trimEnd('.',',',']') }
        .firstOrNull(::valid)
    fun valid(value: String): Boolean = runCatching {
        require(value.length in 5..4096 && value.none { it.isISOControl() })
        val u = URI(value)
        if (u.scheme.equals("geo", true)) {
            val coordinates = u.rawSchemeSpecificPart.substringBefore('?').substringBefore(';').split(',')
            coordinates.size in 2..3 && PersonalLimits.point(coordinates[0].toDouble(), coordinates[1].toDouble())
        } else {
            val host = u.host?.lowercase().orEmpty()
            u.scheme.equals("https", true) && u.userInfo == null && (u.port == -1 || u.port == 443) &&
                (host == "maps.app.goo.gl" || (host == "goo.gl" && u.path.startsWith("/maps/")) ||
                 (google.matches(host) && (host.startsWith("maps.") || u.path == "/maps" || u.path.startsWith("/maps/"))) ||
                 (host == "maps.apple.com") || (host in setOf("www.openstreetmap.org", "openstreetmap.org", "osm.org")))
        }
    }.getOrDefault(false)
}
