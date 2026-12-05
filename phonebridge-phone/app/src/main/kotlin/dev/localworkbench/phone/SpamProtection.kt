package dev.localworkbench.phone

import androidx.core.content.edit

import android.Manifest.permission.READ_CONTACTS
import android.app.role.RoleManager
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import android.telecom.Call
import android.telecom.Connection
import android.telecom.TelecomManager
import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.NumberParseException
import android.telephony.TelephonyManager
import android.util.LruCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.Locale

internal val spamFlags = linkedMapOf(
    "blockPrivate" to "Reject private or withheld callers",
    "blockUnknown" to "Reject numbers outside contacts",
    "trustContacts" to "Always allow saved contacts",
    "allowRepeat" to "Allow repeat callers outside contacts"
)
private val contactFlags = setOf("blockUnknown", "trustContacts")

internal class SpamProtection(private val ctx: Context, private val book: PhoneData,
                              val directory: SpamDirectory = SpamDirectory(ctx),
                              private val attemptsFile: String = "recent_screened_callers") {
    val revision = MutableStateFlow(0L)
    private val region: String get() {
        val telephony = ctx.getSystemService(TelephonyManager::class.java)
        return runCatching { telephony.networkCountryIso }.getOrNull().orEmpty()
            .ifBlank { runCatching { telephony.simCountryIso }.getOrNull().orEmpty() }
            .ifBlank { Locale.getDefault().country }.uppercase(Locale.ROOT)
    }
    private val phones by lazy { PhoneNumberUtil.getInstance() }
    private fun canonical(number: String, country: String): String {
        if (number.startsWith('+')) return number
        return try {
            val parsed = phones.parse(number, country)
            if (phones.isPossibleNumber(parsed)) phones.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164) else number
        } catch (_: NumberParseException) { number }
    }
    private fun aliases(raw: String, key: String, country: String): Set<String> = buildSet {
        add(raw); add(key)
        if (key.startsWith('+')) try {
            val parsed = phones.parse(key, "ZZ")
            if (phones.getCountryCodeForRegion(country) == parsed.countryCode)
                add(numberKey(phones.format(parsed, PhoneNumberUtil.PhoneNumberFormat.NATIONAL)))
        } catch (_: NumberParseException) { }
    }
    private fun changed() = revision.update { it + 1 }
    fun options() = with(book.prefs) { SpamOptions(getString("spamMode", WARN) ?: WARN,
        getBoolean("blockPrivate", false), getBoolean("blockUnknown", false),
        getBoolean("trustContacts", false), getBoolean("allowRepeat", false)) }

    fun setOption(key: String, value: Any) {
        book.prefs.edit {
            if (key == "spamMode") {
                require(value is String && value in spamModes) { "Unknown protection mode" }
                putString(key, value)
            } else {
                require(key in spamFlags && value is Boolean) { "Unknown spam option" }
                require(!value || key !in contactFlags || ctx.granted(READ_CONTACTS)) { "Grant contacts access on the phone first" }
                putBoolean(key, value)
            }
        }
        changed()
    }
    fun changeRule(kind: String, input: String, add: Boolean) {
        val raw = cleanPattern(input, kind)
        val value = if (add && kind in listOf("allow","block")) canonical(raw, region) else raw
        require(!add || kind != "block" || ctx.safeForRemoteNumber(raw)) { "Emergency numbers cannot be blocked" }
        directory.rule(kind, value, add)
        changed()
    }
    fun import(name: String, stream: InputStream, active: () -> Boolean = { true }): Int {
        val country = region
        val count = directory.replace(name, stream, { canonical(it, country) }, active)
        changed()
        return count
    }
    fun removeSource(name: String) { directory.remove(name); changed() }

    fun snapshot(): JSONObject {
        val p = book.prefs
        val opt = JSONObject().put("spamMode", options().mode)
        spamFlags.keys.forEach { opt.put(it, p.getBoolean(it, false)) }
        return JSONObject().put("options", opt).put("contactsAccess", ctx.granted(READ_CONTACTS))
            .put("screeningRole", ctx.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING))
            .put("rules", JSONArray().apply { directory.rules().forEach { put(JSONObject().put("kind",it.kind).put("value",it.value)) } })
            .put("sources", JSONArray().apply { directory.sources().forEach { put(JSONObject().put("name",it.name).put("count",it.count)) } })
    }

    private val history by lazy { ctx.getSharedPreferences(attemptsFile, Context.MODE_PRIVATE) }
    // A call can arrive through both Telecom services. Its creation timestamp is stable across callbacks.
    @Synchronized private fun attempts(number: String, created: Long?, now: Long): Int {
        val first = now - REPEAT_WINDOW
        val times = history.getString(number, "").orEmpty().split(',').mapNotNull(String::toLongOrNull)
            .filter { it in first..now }.toMutableSet()
        if (created == null || created !in first..now || !times.add(created)) return times.size
        val edit = history.edit()
        val others = history.all.filterKeys { it != number }
        val active = others.mapNotNull { (k, v) ->
            val last = (v as? String)?.substringAfterLast(',')?.toLongOrNull()
            if (last == null || last !in first..now) { edit.remove(k); null } else k to last
        }
        active.sortedByDescending { it.second }.drop(255).forEach { edit.remove(it.first) }
        val recent = times.sorted().takeLast(32)
        edit.putString(number, recent.joinToString(",")).apply()
        return recent.size
    }

    private fun savedContact(number: String): Boolean? {
        if (!ctx.granted(READ_CONTACTS)) return null
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return runCatching { ctx.contentResolver.query(uri, arrayOf(PhoneLookup._ID), null, null, null)?.use { it.moveToFirst() } }.getOrNull()
    }

    fun assess(number: String, created: Long? = null, failedVerification: Boolean = false,
               now: Long = System.currentTimeMillis(), contactLookup: (String) -> Boolean? = ::savedContact): SpamDecision {
        val raw = cleanPattern(number, "block")
        if (!ctx.safeForRemoteNumber(raw)) return SpamDecision(reason = "Protected number")
        val country = region
        val key = canonical(raw, country)
        val numbers = aliases(raw, key, country)
        val opts = options()
        val contact = if (opts.blockUnknown || opts.trustContacts) contactLookup(raw) else null
        if (opts.trustContacts && contact == null) return SpamDecision(reason = "Contacts unavailable")
        val count = attempts(key, created, now)
        val (community, sources) = directory.lookup(key)
        val local = numbers.firstNotNullOfOrNull(book::reputation)
        return decideSpam(opts, numbers, directory.rules(), contact, local, community, sources, failedVerification, count)
    }

    private val cache = LruCache<Pair<String, Long>, SpamDecision>(64)

    suspend fun screen(app: PhoneApp, details: Call.Details, inDialer: Boolean): SpamDecision {
        val presentation = details.handlePresentation
        val hidden = inDialer && presentation in listOf(TelecomManager.PRESENTATION_RESTRICTED,
            TelecomManager.PRESENTATION_UNKNOWN, TelecomManager.PRESENTATION_UNAVAILABLE)
        val caller = ScreeningCaller(
            number = details.handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart,
            createdAt = details.creationTimeMillis, hidden = hidden,
            incoming = details.callDirection == Call.Details.DIRECTION_INCOMING,
            protected = details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) ||
                details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) ||
                details.hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL) ||
                (inDialer && !hidden && presentation != TelecomManager.PRESENTATION_ALLOWED),
            verificationFailed = details.callerNumberVerificationStatus == Connection.VERIFICATION_STATUS_FAILED)
        return screen(app.main, caller, inDialer) { ctx.isSimLine(details.accountHandle) }
    }

    // Keep slow providers and imports off Telecom's main thread. A late lookup can never reject a call.
    suspend fun screen(scope: CoroutineScope, caller: ScreeningCaller, inDialer: Boolean, isSim: () -> Boolean): SpamDecision {
        if (!caller.incoming || caller.protected) return SpamDecision()
        val key = caller.number.orEmpty() to caller.createdAt
        val work = scope.async(Dispatchers.IO) {
            if (inDialer && !isSim()) return@async SpamDecision()
            if (caller.hidden) return@async SpamDecision(options().blockPrivate, reason = "Private caller")
            val number = caller.number ?: return@async SpamDecision()
            if (inDialer && key.second > 0) cache.get(key)?.let { return@async it }
            assess(number, caller.createdAt, caller.verificationFailed)
        }
        val decision = try { withTimeoutOrNull(1200) { work.await() } ?: SpamDecision() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { SpamDecision() }
        finally { work.cancel() }
        if (!inDialer && key.second > 0 && key.first.isNotEmpty()) cache.put(key, decision)
        return decision
    }
}

internal data class ScreeningCaller(val number: String?, val createdAt: Long, val incoming: Boolean = true,
                                    val protected: Boolean = false, val hidden: Boolean = false,
                                    val verificationFailed: Boolean = false)
