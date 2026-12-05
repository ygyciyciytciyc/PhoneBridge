package dev.localworkbench.phonebridge

import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.telecom.TelecomManager
import dev.localworkbench.telecomipc.CallWire as Wire
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID

/** An authenticated PC session may use the selected local dialer while desktop calling is enabled. */
class LocalDialerClient(private val app: Bridge) {
    private val telecom = app.getSystemService(TelecomManager::class.java)
    var selected = false; private set
    val ready = MutableStateFlow(false)
    val preview = MutableStateFlow<String?>(null)
    var canDial = false; private set
    var hasVideo = false; private set
    var spamManagement = false; private set
    private var muted: Boolean? = null
    private var nextAttempt = 0L
    private var channel: Channel? = null
    private val pending = mutableMapOf<String,CompletableDeferred<String>>()

    private fun selectedNow() = runCatching { telecom.defaultDialerPackage == Wire.PHONE }.getOrDefault(false)
    private fun enabled(): Boolean {
        val p = app.prefs.value
        return p.enabled && p.calls && p.desktopMode && app.link.authenticated
    }

    private fun presenterReady(): Boolean {
        val pc = app.link.desktop ?: return false
        return enabled() && pc.awake && pc.unlocked && pc.notifications &&
            SystemClock.elapsedRealtime() - app.link.beatAt in 0..10000
    }
    private data class Policy(val video: Boolean, val id: String?, val present: Boolean, val voiceEndpoint: String)
    private fun policy() = Policy(app.prefs.value.carrierVideo, preview.value, presenterReady(),
        app.link.desktop?.takeIf { enabled() && it.hfp }?.voiceEndpointName.orEmpty().take(248))
    private fun Bundle.putPolicy(p: Policy) {
        putBoolean("video", p.video); putBoolean("present", p.present)
        putString("preview", p.id); putString(Wire.VOICE_ENDPOINT, p.voiceEndpoint)
    }

    private inner class Channel : ServiceConnection {
        val token = UUID.randomUUID().toString()
        var remote: Messenger? = null
        var policy: Policy? = null
        val inbox = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (channel === this && message.arg1 == Wire.VERSION &&
                Wire.trustedUid(app, message.sendingUid, Wire.PHONE) &&
                message.data.getString("session") == token && enabled()) receive(message)
            true
        })
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (channel !== this || !selectedNow() || !enabled()) { if(channel===this) close(); return }
            remote = Messenger(binder)
            val first = this@LocalDialerClient.policy()
            policy = first
            send(Wire.SUBSCRIBE) { putPolicy(first) }
        }
        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()
        fun lost() {
            if (channel !== this) return
            nextAttempt = SystemClock.elapsedRealtime() + 1500
            close()
            app.snapshot()
        }
        fun send(kind: Int, fields: Bundle.() -> Unit = {}): Boolean {
            val service = remote ?: return false
            return try { service.send(Wire.message(kind, token, inbox, fields)); true }
            catch (_: RemoteException) { lost(); false }
        }
    }

    fun reconcile() {
        val chosen = selectedNow()
        if (selected != chosen) {
            close()
            selected = chosen
            app.calls.forgetCellular()
            app.sendCallsSnapshot()
            nextAttempt = 0
        }
        if (!selected || !enabled()) { close(); return }
        val current = channel
        if (current != null) {
            if (current.remote != null) updatePolicy(current)
            return
        }
        if (SystemClock.elapsedRealtime() < nextAttempt) return
        nextAttempt = SystemClock.elapsedRealtime() + 4000
        if (app.packageManager.checkSignatures(app.packageName,Wire.PHONE) != PackageManager.SIGNATURE_MATCH) return
        val target = Intent().setComponent(ComponentName(Wire.PHONE,Wire.SERVICE))
        val created = Channel()
        channel = created
        val bound = try { app.bindService(target, created, Context.BIND_AUTO_CREATE) } catch (_: SecurityException) { false }
        if (!bound) { channel=null; runCatching { app.unbindService(created) } }
    }

    fun close() {
        val c = channel ?: return
        resetPreview(null)
        channel = null
        runCatching { c.remote?.send(Wire.message(Wire.UNSUBSCRIBE,c.token,c.inbox)) }
        runCatching { app.unbindService(c) }
        ready.value=false; canDial=false; hasVideo=false; spamManagement=false; muted=null; preview.value=null
        pending.values.forEach { it.complete("Phone app disconnected") }
        pending.clear()
        if (app.calls.forgetCellular()) app.sendCallsSnapshot()
    }
    private fun updatePolicy(c: Channel) {
        val video = app.prefs.value.carrierVideo
        if (!video) resetPreview(null)
        val desired = policy()
        if (c.policy == desired) return
        c.policy = desired
        c.send(Wire.POLICY) { putPolicy(desired) }
    }
    fun setPreview(id: String?) {
        if (id!=null && (!ready.value || !app.prefs.value.carrierVideo || app.calls.get(id)?.videoState!="video" || app.calls.protected(id))) return
        resetPreview(id)
        channel?.let(::updatePolicy)
    }

    private fun resetPreview(id: String?) {
        val old = preview.value
        if (old == id) return
        preview.value = id
        if (old != null) app.link.send(Frame("call.video.stopped",obj("callId" to old)))
    }
    private fun receive(message: Message) {
        val b = message.data
        when (message.what) {
            Wire.STATE -> {
                if (!b.getBoolean("default") || !selectedNow()) { close(); app.refresh(); return }
                val rows = runCatching {
                    val raw = b.getString("rows") ?: return
                    require(raw.length <= 96000)
                    val entries = wire.parseToJsonElement(raw).jsonArray
                    require(entries.size <= 32)
                    entries.map { row ->
                        val call = wire.decodeFromJsonElement<CallSession>(row)
                        require(UUID.fromString(call.id).toString()==call.id && call.provider=="cellular")
                        call to row.jsonObject.b("protected")
                    }.also { require(it.distinctBy { row -> row.first.id }.size==it.size) }
                }.getOrNull() ?: return
                ready.value=true; canDial=b.getBoolean("dial"); hasVideo=b.getBoolean("video")
                spamManagement = b.getBoolean(Wire.SPAM_CAPABILITY)
                app.calls.fromDialer(rows)
                val streaming = preview.value
                if (streaming!=null && rows.none { it.first.id==streaming && it.first.videoState=="video" && it.first.state==Phase.ACTIVE && !it.second }) setPreview(null)
                val currentMute=b.getBoolean("muted")
                if (muted!=currentMute) {
                    muted=currentMute
                    app.link.send(Frame("call.audio.changed",obj("muted" to currentMute)))
                }
                app.refresh()
            }
            Wire.SPAM_STATE -> {
                if (!spamManagement || !selectedNow()) return
                val data = b.getString("policy")
                if (data != null && data.length <= 96000) {
                    val policy = runCatching { wire.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
                    app.link.send(Frame("spam.state", policy))
                }
                b.getString("preview")?.let { app.link.send(Frame("spam.preview", obj("description" to it.take(512)))) }
            }
            Wire.RESULT -> pending[b.getString("id")]?.complete(b.getString("reason") ?: "Missing dialer result")
            Wire.EVENT -> {
                val id=b.getString("callId") ?: return
                val type=b.getString("type") ?: return
                if (type=="call.present") {
                    val current = channel ?: return
                    val round = b.getInt("round")
                    app.scope.launch {
                        val call = app.calls.get(id)
                        val shown = presenterReady() && call?.state in setOf(Phase.INCOMING, Phase.RINGING) &&
                            !app.calls.protected(id) && app.link.confirmed(Frame("call.present",obj("callId" to id)),650)
                        if (channel === current) current.send(Wire.PRESENTATION) {
                            putString("callId",id); putInt("round",round); putBoolean("shown",shown && presenterReady())
                        }
                    }
                } else if (type=="call.video.stopped") {
                    b.getString("reason")?.let { app.notice.value=it; if(preview.value==id)setPreview(null) }
                    app.link.send(Frame(type,obj("callId" to id)))
                } else if (type in setOf("call.video.requested","call.video.changed") && app.prefs.value.carrierVideo &&
                    app.calls.get(id)!=null && !app.calls.protected(id)) app.link.send(Frame(type,obj("callId" to id)))
            }
            Wire.FRAME -> {
                val id=b.getString("callId")
                if (id!=null && preview.value==id && app.prefs.value.carrierVideo && app.calls.get(id)?.videoState=="video" && !app.calls.protected(id))
                    b.getByteArray("jpeg")?.let { app.link.videoFrame(id,it) }
                channel?.send(Wire.FRAME_RECEIVED)
            }
        }
    }
    fun handles(f: Frame) = selected && (f.type in Wire.spamCommands || f.type == "device.dialer.probe" || f.type.startsWith("call.") &&
        (f.type == "call.dial" || app.calls.get(f.payload.s("callId"))?.provider in listOf(null,"cellular")))

    suspend fun execute(f: Frame): String {
        if (!enabled() || !ready.value || !selectedNow()) return "Desktop calling is off or the phone app is unavailable"
        if ((f.type.startsWith("call.video.") || f.payload.b("video") || f.payload.b("receiveVideo")) && !app.prefs.value.carrierVideo)
            return "Carrier video is off in Companion"
        if (f.type in setOf("call.video.display.start","call.video.display.stop")) {
            val id = f.payload.s("callId")
            val call = app.calls.get(id) ?: return "Call has ended"
            val action = f.type.removePrefix("call.")
            if (app.calls.protected(id) || action !in call.capabilities) return "Video display is unavailable"
            setPreview(if (action.endsWith("start")) id else null)
            return "accepted"
        }
        if ((f.type == "call.dial" || f.type == "call.validateDial") && !canDial) return "The phone app cannot dial"
        if (f.type in Wire.spamCommands && !spamManagement) return "Update PhoneBridge Phone to manage spam protection"
        val timeout = if (f.type == "spam.import.commit") 55_000L else 4500L
        val c=channel ?: return "Phone app is disconnected"
        val waiter=CompletableDeferred<String>()
        pending[f.id]=waiter
        return try {
            val sent=c.send(Wire.COMMAND) {
                putString("id",f.id); putString("type",f.type); putString("payload",f.payload.toString())
                putLong("deadline", SystemClock.elapsedRealtime()+timeout)
            }
            if (!sent) "Phone app is unavailable"
            else withTimeoutOrNull(timeout + 250) { waiter.await() } ?: "Phone app did not confirm the command"
        } finally { pending.remove(f.id) }
    }
}
