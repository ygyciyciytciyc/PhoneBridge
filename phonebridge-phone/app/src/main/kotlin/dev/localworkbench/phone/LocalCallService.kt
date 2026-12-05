package dev.localworkbench.phone

import android.Manifest
import android.app.Service
import android.content.Intent
import android.os.*
import android.telecom.*
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.localworkbench.telecomipc.CallWire as Wire
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal fun desktopEndpoint(endpoints: List<CallEndpoint>, name: String): CallEndpoint? {
    if (name.isBlank()) return null
    return endpoints.singleOrNull { it.endpointType == CallEndpoint.TYPE_BLUETOOTH &&
        it.endpointName.toString().trim().equals(name.trim(), ignoreCase=true) }
}

/** Present only while the matching, signed Companion binds. Telecom owns the call lifecycle. */
class LocalCallService : Service() {
    private val app get() = application as PhoneApp
    private val handler = Handler(Looper.getMainLooper())
    private val inbox = Messenger(Handler(Looper.getMainLooper()) { receive(it); true })
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var subscriber: Messenger? = null
    private var death: IBinder.DeathRecipient? = null
    private var session = ""
    private var videoAllowed by androidx.compose.runtime.mutableStateOf(false)
    val desktopVideoEnabled get() = subscriber != null
    private var canPresent = false
    private var voiceEndpointName = ""
    private var framePending = false
    private var spamSession: SpamDesktopSession? = null
    private var spamWatch: Job? = null

    override fun onBind(intent: Intent): IBinder = inbox.binder
    override fun onUnbind(intent: Intent): Boolean { detach(); return false }
    override fun onDestroy() { detach(); jobs.cancel(); super.onDestroy() }

    private fun detach() {
        spamSession?.close()
        spamSession = null
        spamWatch?.cancel()
        spamWatch = null
        val binder = subscriber?.binder
        death?.let { recipient -> runCatching { binder?.unlinkToDeath(recipient, 0) } }
        death = null
        subscriber = null
        session = ""
        videoAllowed = false
        canPresent = false
        voiceEndpointName = ""
        app.calls.service?.desktopAlertLost()
        framePending = false
        app.previewCallId = null
        app.display.close()
        if (app.localCalls === this) app.localCalls = null
        jobs.coroutineContext.cancelChildren()
    }

    private fun receive(message: Message) {
        if (message.arg1 != Wire.VERSION || !Wire.trustedUid(this, message.sendingUid, Wire.COMPANION)) return
        val data = message.data
        val token = data.getString("session") ?: return
        val callback = message.replyTo ?: return
        if (message.what == Wire.SUBSCRIBE) {
            if (runCatching { UUID.fromString(token).toString() == token }.getOrDefault(false).not()) return
            detach()
            val recipient = IBinder.DeathRecipient { handler.post { if (session == token) detach() } }
            try { callback.binder.linkToDeath(recipient, 0) } catch (_: RemoteException) { return }
            spamSession = SpamDesktopSession(app.spam)
            session = token
            subscriber = callback
            death = recipient
            videoAllowed = data.getBoolean("video")
            canPresent = data.getBoolean("present")
            voiceEndpointName = data.getString(Wire.VOICE_ENDPOINT).orEmpty().take(248)
            app.localCalls = this
            snapshot()
            return
        }
        if (session != token || subscriber?.binder != callback.binder) return
        when (message.what) {
            Wire.UNSUBSCRIBE -> detach()
            Wire.FRAME_RECEIVED -> framePending = false
            Wire.PRESENTATION -> app.calls.service?.desktopShown(data.getString("callId").orEmpty(), data.getInt("round"), data.getBoolean("shown"))
            Wire.POLICY -> {
                canPresent = data.getBoolean("present")
                voiceEndpointName = data.getString(Wire.VOICE_ENDPOINT).orEmpty().take(248)
                if (!canPresent) app.calls.service?.desktopAlertLost()
                videoAllowed = data.getBoolean("video")
                val id = data.getString("preview")
                app.previewCallId = app.calls.entries.singleOrNull { it.id == id && canPreview(it) }?.id
                if (app.previewCallId == null) framePending = false
                snapshot()
            }
            Wire.COMMAND -> jobs.launch {
                val id = data.getString("id") ?: return@launch
                val deadline = data.getLong("deadline")
                val type = data.getString("type").orEmpty()
                val maxAge = if (type == "spam.import.commit") 60_000L else 6000L
                val result = if (deadline - SystemClock.elapsedRealtime() !in 1..maxAge || !app.role())
                    "Phone control request has expired or the default phone app changed"
                else try {
                    execute(type, JSONObject(data.getString("payload") ?: "{}"), deadline)
                } catch (_: CancellationException) { return@launch }
                catch (_: Exception) { "Android could not complete this call action" }
                if (session == token) send(Wire.RESULT) { putString("id", id); putString("reason", result) }
            }
        }
    }

    private fun send(kind: Int, fields: Bundle.() -> Unit = {}): Boolean {
        val client = subscriber ?: return false
        return try { client.send(Wire.message(kind, session, fields = fields)); true }
        catch (_: RemoteException) { detach(); false }
    }

    private fun safe(e: Entry) = app.isSimLine(e.details.accountHandle) && !e.emergency(app) && app.safeForRemoteNumber(e.number)
    private fun canPreview(e: Entry) = app.role() && videoAllowed && VideoProfile.isReceptionEnabled(e.details.videoState) && e.call.videoCall != null && e.state == Call.STATE_ACTIVE && safe(e)
    private fun sim(handle: PhoneAccountHandle?): String? {
        if (handle == null) return null
        return try {
            getSystemService(TelephonyManager::class.java).getSubscriptionId(handle)
                .takeIf(SubscriptionManager::isValidSubscriptionId)?.toString()
        } catch (_: SecurityException) { null }
    }

    fun snapshot() {
        if (subscriber == null) return
        val isDefault = app.role()
        val pcEndpoint = desktopEndpoint(app.calls.endpoints, voiceEndpointName)
        val onDesktop = pcEndpoint != null && app.calls.endpoint?.identifier == pcEndpoint.identifier
        val rows = JSONArray()
        if (isDefault) app.calls.entries.filter { it.state != Call.STATE_DISCONNECTED && app.isSimLine(it.details.accountHandle) }.take(32).forEach { e ->
            val allowed = safe(e)
            val caps = JSONArray()
            if (allowed) {
                if (e.incoming) {
                    caps.put("answer").put("reject")
                    if (videoAllowed && e.isVideo && e.call.videoCall != null) caps.put("answer.video")
                } else {
                    caps.put("hangup")
                    if (e.state == Call.STATE_ACTIVE) {
                        caps.put("mute").put("dtmf")
                        if (pcEndpoint != null && !onDesktop) caps.put("transfer.desktop")
                        if (app.calls.endpoint?.endpointType != CallEndpoint.TYPE_EARPIECE &&
                            app.calls.endpoints.any { it.endpointType == CallEndpoint.TYPE_EARPIECE }) caps.put("transfer.phone")
                        if (app.calls.endpoint?.endpointType != CallEndpoint.TYPE_SPEAKER &&
                            app.calls.endpoints.any { it.endpointType == CallEndpoint.TYPE_SPEAKER }) caps.put("transfer.speaker")
                    }
                }
                if (e.details.can(Call.Details.CAPABILITY_HOLD)) {
                    if (e.state == Call.STATE_HOLDING) caps.put("resume")
                    if (e.state == Call.STATE_ACTIVE) caps.put("hold")
                }
                if (e.call.conferenceableCalls.any { other -> app.calls.entries.any { it.call === other && safe(it) } }) caps.put("conference")
                if (videoAllowed && e.call.videoCall != null) {
                    if (!e.isVideo && e.id !in app.calls.videoRequestedAt && e.details.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX)) caps.put("video.request")
                    if (e.isVideo) caps.put("video.disable")
                    if (canPreview(e)) caps.put(if (app.previewCallId == e.id) "video.display.stop" else "video.display.start")
                    if (e.id in app.calls.upgrades) caps.put("video.accept").put("video.reject")
                }
            }
            val state = when (e.state) {
                Call.STATE_ACTIVE -> "ACTIVE"
                Call.STATE_HOLDING -> "HOLDING"
                Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> "INCOMING"
                Call.STATE_DIALING -> "DIALING"
                Call.STATE_DISCONNECTING -> "DISCONNECTING"
                else -> "CONNECTING"
            }
            rows.put(JSONObject().put("id", e.id).put("provider", "cellular").put("state", state)
                .put("protected", !allowed).put("number", e.number.take(128).takeIf { allowed })
                .put("contactName", e.name.take(256).takeIf { allowed })
                .put("direction", when (e.details.callDirection) {
                    Call.Details.DIRECTION_INCOMING -> "incoming"
                    Call.Details.DIRECTION_OUTGOING -> "outgoing"
                    else -> "unknown"
                }).put("createdAt", e.details.creationTimeMillis)
                .put("connectedAt", e.details.connectTimeMillis.takeIf { it > 0 })
                .put("videoState", if (e.isVideo) "video" else "voice")
                .put("videoRequestedAt", app.calls.videoRequestedAt[e.id]?.takeIf { allowed && videoAllowed })
                .put("simId", sim(e.details.accountHandle))
                .put("audioRoute", if (onDesktop) "desktop" else app.calls.endpoint?.let{ routeName(it.endpointType) } ?: "unknown")
                .put("capabilities", caps))
        }
        if (app.previewCallId != null && app.calls.entries.none { it.id == app.previewCallId && canPreview(it) }) app.previewCallId = null
        app.display.select(app.calls.entries.find { it.id == app.previewCallId && canPreview(it) })
        send(Wire.STATE) {
            putBoolean(Wire.SPAM_CAPABILITY, isDefault)
            putBoolean("default", isDefault)
            putBoolean("dial", isDefault && app.granted(Manifest.permission.CALL_PHONE) && app.lines().isNotEmpty())
            putBoolean("video", videoAllowed && app.calls.entries.any { it.call.videoCall != null && safe(it) })
            putBoolean("muted", app.calls.muted)
            putString("rows", rows.toString())
        }
    }

    fun requestPresentation(e: Entry, round: Int): Boolean {
        if (!canPresent || !app.role() || !e.incoming || !safe(e)) return false
        snapshot()
        return send(Wire.EVENT) { putString("type","call.present"); putString("callId",e.id); putInt("round",round) }
    }

    fun videoEvent(e: Entry, requested: Boolean) {
        if (app.role() && videoAllowed && safe(e)) send(Wire.EVENT) {
            putString("type", if (requested) "call.video.requested" else "call.video.changed"); putString("callId", e.id)
        }
    }

    fun preview(e: Entry, bytes: ByteArray) {
        if (framePending || app.previewCallId != e.id || bytes.size !in 1..88000 || !canPreview(e)) return
        framePending = send(Wire.FRAME) { putString("callId", e.id); putByteArray("jpeg", bytes) }
    }
    fun stopPreview(id: String, error: String? = null) {
        if (error != null && app.previewCallId == id) { app.previewCallId = null; snapshot() }
        framePending = false
        send(Wire.EVENT) { putString("type", "call.video.stopped"); putString("callId", id); putString("reason", error) }
    }

    private suspend fun execute(type: String, p: JSONObject, deadline: Long): String {
        if (type in Wire.spamCommands) {
            val current = spamSession ?: return "Phone app disconnected"
            return try {
                val preview = withContext(Dispatchers.IO) {
                    current.execute(type, p) { SystemClock.elapsedRealtime() < deadline }
                }
                if (current !== spamSession) return "Desktop session changed"
                if (type == "spam.get") {
                    spamWatch?.cancel()
                    spamWatch = jobs.launch {
                        app.spam.revision.collect {
                            val policy = withContext(Dispatchers.IO) { app.spam.snapshot().toString() }
                            if (spamSession === current) send(Wire.SPAM_STATE) { putString("policy", policy) }
                        }
                    }
                }
                if (preview != null) send(Wire.SPAM_STATE) { putString("preview", preview) }
                "accepted"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.localizedMessage?.take(160) ?: "Invalid spam protection request" }
        }
        if (type == "device.dialer.probe") return "accepted"
        if (type == "call.dial" || type == "call.validateDial") {
            val n = p.optString("number")
            if (!n.matches(Regex("[+]?[0-9]{3,15}")) || !app.safeForRemoteNumber(n) || app.calls.entries.isNotEmpty())
                return "Unavailable number or busy line"
            val lines = app.lines()
            val requested = p.optString("simId")
            val preferred = app.book.prefs.getString("sim", "System default")
            val defaultHandle = try { getSystemService(TelecomManager::class.java).getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL) }
                catch (_: SecurityException) { null }
            val line = when {
                requested.isNotEmpty() -> lines.singleOrNull { sim(it.handle) == requested } ?: return "Unknown SIM"
                lines.isEmpty() -> return "No SIM line available"
                preferred == "Always ask" && lines.size > 1 -> return "Choose a SIM for this call"
                else -> lines.find { it.key == preferred } ?: lines.singleOrNull()
                    ?: lines.find { it.handle == defaultHandle } ?: return "Choose a SIM for this call"
            }
            val video = p.optBoolean("video")
            if (video) {
                if (!videoAllowed || !line.video) return "Video unavailable on this SIM"
            }
            if (type == "call.validateDial") return "accepted"
            return if (app.place(n, video, line, VideoProfile.STATE_RX_ENABLED)) "accepted" else "Telecom declined the call"
        }
        val e = app.calls.entries.find { it.id == p.optString("callId") } ?: return "Call has ended"
        if (!safe(e)) return "Protected call"
        val call = e.call
        when (type) {
            "call.answer" -> {
                if (!e.incoming) return "Call is no longer ringing"
                if (p.optBoolean("receiveVideo") && (!videoAllowed || call.videoCall == null || !e.isVideo)) return "Video unavailable"
                call.answer(if (p.optBoolean("receiveVideo")) VideoProfile.STATE_RX_ENABLED else VideoProfile.STATE_AUDIO_ONLY)
            }
            "call.reject" -> if (e.incoming) call.reject(false, null) else return "Call is no longer ringing"
            "call.hangup" -> call.disconnect()
            "call.hold" -> if (e.state == Call.STATE_ACTIVE && e.details.can(Call.Details.CAPABILITY_HOLD)) call.hold() else return "Hold unavailable"
            "call.resume" -> if (e.state == Call.STATE_HOLDING && e.details.can(Call.Details.CAPABILITY_HOLD)) call.unhold() else return "Resume unavailable"
            "call.dtmf" -> {
                val digit = p.optString("tone").singleOrNull() ?: return "Invalid tone"
                if (!app.calls.dtmf(e, digit)) return "Tone unavailable"
                e.keypadGeneration++ // A desktop keypad takes over from any local sequence.
            }
            "call.mute" -> app.calls.service?.setMuted(p.optBoolean("muted")) ?: return "Audio unavailable"
            "call.transfer.phone","call.transfer.speaker","call.transfer.desktop" -> {
                if (e.state != Call.STATE_ACTIVE) return "Call is no longer active"
                val target = when (type) {
                    "call.transfer.desktop" -> desktopEndpoint(app.calls.endpoints, voiceEndpointName)
                    "call.transfer.speaker" -> app.calls.endpoints.singleOrNull { it.endpointType == CallEndpoint.TYPE_SPEAKER }
                    else -> app.calls.endpoints.singleOrNull { it.endpointType == CallEndpoint.TYPE_EARPIECE }
                } ?: return "Call endpoint unavailable"
                val service = app.calls.service ?: return "Audio unavailable"
                val result = CompletableDeferred<Boolean>()
                service.requestCallEndpointChange(target, mainExecutor, object : OutcomeReceiver<Void, CallEndpointException> {
                    override fun onResult(value: Void?) { result.complete(true) }
                    override fun onError(error: CallEndpointException) { result.complete(false) }
                })
                val confirmed = withTimeoutOrNull((deadline - SystemClock.elapsedRealtime() - 50).coerceIn(1, 3500)) { result.await() }
                return if (confirmed == true) "accepted" else "Android did not confirm the selected audio route"
            }
            "call.conference" -> {
                val other = app.calls.entries.find { it.id == p.optString("otherId") && safe(it) } ?: return "Second call unavailable"
                if (other.call !in call.conferenceableCalls) return "Conference unavailable"
                call.conference(other.call)
            }
            "call.open" -> app.calls.service?.onBringToForeground(false) ?: return "Call screen unavailable"
            "call.video.request","call.video.disable","call.video.accept","call.video.reject" -> {
                val vc = call.videoCall ?: return "Video unavailable"
                if (!videoAllowed) return "Carrier video is off in Companion"
                when (type) {
                    "call.video.request" -> {
                        if (e.state != Call.STATE_ACTIVE || !e.details.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX)) return "Video unavailable"
                        if (!app.calls.requestVideo(e, VideoProfile.STATE_RX_ENABLED)) return "Video change already pending or unavailable"
                    }
                    "call.video.disable" -> vc.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_AUDIO_ONLY))
                    else -> {
                        val proposed = app.calls.upgrades[e.id] ?: return "Video request expired"
                        val state = if (type.endsWith("reject")) e.details.videoState else if(p.optBoolean("voiceOnly")) VideoProfile.STATE_AUDIO_ONLY else proposed.videoState and VideoProfile.STATE_RX_ENABLED
                        vc.sendSessionModifyResponse(VideoProfile(state))
                        app.calls.upgrades.remove(e.id); videoEvent(e, false); snapshot()
                    }
                }
            }
            else -> return "Unsupported call control"
        }
        if (type !in setOf("call.answer", "call.reject", "call.hangup", "call.hold", "call.resume")) return "accepted"
        val observed = withTimeoutOrNull((deadline-SystemClock.elapsedRealtime()-100).coerceIn(1,3500)) {
            snapshotFlow {
                app.calls.revision
                app.calls.entries.find { it.id == e.id }?.state ?: Call.STATE_DISCONNECTED
            }.first { state -> when (type) {
                "call.answer","call.resume" -> state in setOf(Call.STATE_ACTIVE,Call.STATE_HOLDING,Call.STATE_DISCONNECTED) && (type!="call.resume" || state!=Call.STATE_HOLDING)
                "call.hold" -> state in setOf(Call.STATE_HOLDING,Call.STATE_DISCONNECTED)
                else -> state == Call.STATE_DISCONNECTED
            } }
        }
        return when {
            observed == null -> "Telecom has not confirmed the call changed state"
            observed == Call.STATE_DISCONNECTED && type !in setOf("call.reject","call.hangup") -> "Call has ended"
            else -> "accepted"
        }
    }

    private fun routeName(type: Int) = when(type) {
        CallEndpoint.TYPE_EARPIECE -> "earpiece"
        CallEndpoint.TYPE_SPEAKER -> "speaker"
        CallEndpoint.TYPE_WIRED_HEADSET -> "wired"
        CallEndpoint.TYPE_BLUETOOTH -> "bluetooth"
        else -> "unknown"
    }
}
