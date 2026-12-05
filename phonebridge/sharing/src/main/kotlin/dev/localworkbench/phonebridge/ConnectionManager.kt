package dev.localworkbench.phonebridge

import android.net.*
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

fun CoroutineScope.launchMain(block: suspend CoroutineScope.() -> Unit) = launch(Dispatchers.Main.immediate,block=block)
data class Link(val state: String = "Disconnected", val peer: String = "", val authenticated: Boolean = false,
    val latency: Long? = null, val error: String = "", val jitter: Double? = null)
class ConnectionManager(private val app: SharingApplication) {
    val ui = MutableStateFlow(Link())
    @Volatile private var desktopSocket: java.net.Socket? = null
    internal fun observeDesktopTransfer(probe: TransferProbe) {
        if (authenticated) desktopSocket?.let { probe.attach(it) }
    }
    private var socket: WebSocket? = null
    private var client: OkHttpClient? = null
    @Volatile private var generation = 0
    private var retry: Job? = null
    private var watchdog: Job? = null
    private var delayMs = 1000L
    private var running = false
    private var connecting: Peer? = null
    @Volatile private var revoking=""
    private var invitation: Invitation? = null
    private var inviteExpiry = 0L
    @Volatile var authenticated = false; private set
    @Volatile var desktop: DesktopStatus? = null; private set
    @Volatile var beatAt = 0L; private set
    @Volatile var statusAt = 0L; private set
    @Volatile var peerId = ""; private set
    private val acks = ConcurrentHashMap<String,CompletableDeferred<Boolean>>()
    private var ping: Pair<String,Long>? = null
    val wifi = DirectWifi(app, ::wifiChanged)

    private fun wifiChanged(switched: Boolean) {
        if (!running) return
        if (switched) {
            retry?.cancel()
            clear()
            if (wifi.route == null) ui.update { it.copy(state="Waiting for Wi-Fi Direct", error="Connect to the desktop in Direct Wi-Fi.") }
            else { delayMs=1000; schedule(0) }
        }
        app.refresh()
    }
    fun start(activePeer: String = app.prefs.value.active) {
        running = true
        wifi.start(invitation?.peer?.id ?: activePeer)
        if (!authenticated && socket == null) schedule(0)
    }
    fun pendingGroup()=invitation?.takeIf { SystemClock.elapsedRealtime()<inviteExpiry }?.peer
    fun pair(i: Invitation) {
        clear(); invitation=i; inviteExpiry=SystemClock.elapsedRealtime()+180_000; delayMs=1000; wifi.tryInvitedGroup(); start(); schedule(0)
    }
    fun stop() {
        running=false; retry?.cancel(); wifi.stop()
        invitation=null; revoking=""; clear(); ui.value=Link()
    }
    fun revoke(id: String, fromDesktop:Boolean=false) {
        app.set { it.copy(recordBackupPeers=it.recordBackupPeers-id,recordRestorePeers=it.recordRestorePeers-id) }
        if (app.desktopFolder.grant.value?.peer == id) app.desktopFolder.stop()
        val active=id==peerId && authenticated
        if(active) { revoking=id;app.resetDesktopSync() }
        app.scope.launch {
            if(active && !fromDesktop) confirmed(Frame("device.revoke"),650)
            val leaving=connecting?.id==id || app.prefs.value.active==id
            val peer=app.prefs.value.peers.find{it.id==id}
            if(leaving)stop()
            app.settings.edit { p -> p.copy(peers=p.peers.filter { it.id!=id },active=if(p.active==id)"" else p.active,
                enabled=p.enabled && p.active!=id, personal=p.personal.copy(clipboardPC=p.personal.clipboardPC.takeUnless{it==id}.orEmpty(), clipboardBlocked=p.personal.clipboardBlocked-id)) }
            if(leaving && peer!=null) {
                try {wifi.leaveJoinedGroup(peer)} catch(e:CancellationException){throw e} catch(_:Exception){ }
            }
        }
    }
    private fun schedule(ms: Long) { retry?.cancel(); retry=app.scope.launch { delay(ms); if (running) open() } }
    private fun clear() {
        generation++; desktopSocket=null; authenticated=false; desktop=null; beatAt=0; statusAt=0; peerId=""; ping=null
        app.recordBackups.disconnect()
        ui.update { it.copy(authenticated=false,latency=null,jitter=null) }
        watchdog?.cancel(); socket?.cancel(); socket=null
        client?.connectionPool?.evictAll(); client?.dispatcher?.executorService?.shutdown(); client=null
        acks.values.forEach { it.complete(false) }; acks.clear()
        app.desktopFolder.disconnected()
        app.personal.clip.desktopLost()
        app.onLinkLost()
    }
    private fun open() {
        if (authenticated) return
        if (invitation!=null && SystemClock.elapsedRealtime()>inviteExpiry) invitation=null
        val proposed = invitation?.peer ?: app.prefs.value.peer ?: run { ui.update { it.copy(state="Ready to pair") }; return }
        if (!app.localNetworkAllowed) { ui.update { it.copy(state="Permission needed", error="Allow local network access to connect.") }; return }
        clear()
        val route = wifi.route ?: run {
            ui.update { it.copy(state="Waiting for Wi-Fi Direct",error="Connect to the desktop in Direct Wi-Fi.") }
            return
        }
        val p=proposed.copy(host=route.host.hostAddress!!)
        connecting=p; val gen=generation
        ui.update { it.copy(state="Connecting",peer=p.name,authenticated=false,latency=null,jitter=null,error="") }
        val http=BridgeSecurity.client(p.pin, wifi.sockets(route) { connected -> if (gen==generation) desktopSocket=connected }); client=http
        val url=HttpUrl.Builder().scheme("https").host(p.host).port(p.port).addPathSegment("bridge").build()
        fun fail(label: String) {
            if (gen!=generation) return
            clear(); ui.update { it.copy(state="Disconnected",authenticated=false,latency=null,jitter=null,error=label) }
            if (running) {
                // A paired station can finish associating just after the phone's last TLS attempt.
                val maximum=if(wifi.route?.owner==true)5_000L else 60_000L
                schedule(delayMs.coerceAtMost(maximum));delayMs=(delayMs*2).coerceAtMost(maximum)
            }
        }
        socket=http.newWebSocket(Request.Builder().url(url).build(),object: WebSocketListener() {
            private var challenged=false
            override fun onMessage(ws: WebSocket, text: String) { app.scope.launchMain {
                if (gen!=generation) return@launchMain
                try {
                    val f=ProtocolManager.decode(text,authenticated=authenticated)
                    if (!authenticated) {
                        when(f.type) {
                            "auth.challenge" -> {
                                require(!challenged && f.payload.s("desktop")==p.id); challenged=true
                                val proof=withContext(Dispatchers.IO) { BridgeSecurity.proof(p,f.payload.s("challenge"),invitation?.secret) }
                                if (gen==generation) ws.send(wire.encodeToString(Frame("auth.proof",proof)))
                            }
                            "auth.ok" -> {
                                require(challenged && f.payload.s("desktop")==p.id)
                                authenticated=true; peerId=p.id; invitation=null; delayMs=1000; wifi.remember(p.id)
                                ui.update { it.copy(state="Connected",peer=p.name,authenticated=true,error="") }
                                val secret=f.payload.s("shareDiscoveryKey")
                                val enrolled=if(secret.matches(Regex("[A-Za-z0-9_-]{43}"))) p.copy(discoveryKey=secret) else p
                                app.settings.edit { it.copy(active=p.id,enabled=true,peers=it.peers.filter { old->old.id!=p.id }+enrolled) }
                                if (gen==generation) { app.onAuthenticated(); app.personal.clip.resumePC(); app.desktopFolder.announce() }
                            }
                            else -> fail("Pairing was not accepted. Use a fresh desktop invitation.")
                        }
                    } else when(f.type) {
                        "desktop.heartbeat" -> {
                            val now=SystemClock.elapsedRealtime()
                            val match=ping?.takeIf { it.first==f.payload.s("echo") }
                            if (match!=null) {
                                beatAt=now;ping=null
                                val rtt=now-match.second
                                ui.update { previous ->
                                    val delta=previous.latency?.let { kotlin.math.abs(rtt-it).toDouble() }
                                    val jitter=if(delta==null) null else previous.jitter?.let { (it*3+delta)/4 } ?: delta
                                    previous.copy(latency=rtt,jitter=jitter)
                                }
                                app.refresh()
                            }
                            if (f.ack) send(ProtocolManager.reply(f,true))
                        }
                        "backup.record.request" -> app.recordBackups.request(f.payload,p.id,gen)
                        "fs.release" -> app.desktopFolder.disconnected()
                        "fs.request" -> app.desktopFolder.request(f.payload, p.id, gen)
                        "desktop.status" -> {
                            val previous=desktop
                            val current=wire.decodeFromJsonElement<DesktopStatus>(f.payload)
                            desktop=current;statusAt=SystemClock.elapsedRealtime()
                            if(previous?.mirrorNotifications!=current.mirrorNotifications)app.notificationPolicyChanged()
                            if(previous?.clipboardAllowed!=true && current.clipboardAllowed)app.personal.clip.resumePC()
                            app.refresh()
                            if(f.ack)send(ProtocolManager.reply(f,true))
                        }
                        "ack" -> acks.remove(f.payload.s("ref"))?.complete(f.payload.b("ok"))
                        "share.returnNetwork" -> Unit // Legacy AP return offers are ignored on P2P.
                        "share.begin","share.chunk","share.endFile","share.commit","share.abort" -> {
                            val accepted=app.sharing.desktopPacket(f.type,f.payload,p.id,gen)
                            if(gen==generation)send(ProtocolManager.reply(f,accepted,if(f.type=="share.begin" && (accepted || receiverFileLimit(app.sharing.desktopPlanReply)!=null))app.sharing.desktopPlanReply else if(accepted)"accepted" else "unavailable"))
                        }
                        "clipboard.receive","clipboard.ended" -> {
                            val ok=app.personal.clip.receive(f.type,f.payload,p.id)
                            if(f.ack && gen==generation)send(ProtocolManager.reply(f,ok))
                        }
                        "desktop.revoke" -> revoke(p.id,true)
                        else -> app.command(f,p.id,gen)
                    }
                } catch (_: Exception) { fail("The desktop sent an invalid protocol message.") }
            } }
            override fun onMessage(ws: WebSocket, bytes: ByteString) { app.scope.launchMain { fail("Unexpected binary message.") } }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { app.scope.launchMain {
                if(gen==generation) android.util.Log.i("PhoneBridge","Connection failed: "+t.javaClass.simpleName)
                fail("Desktop unavailable or identity could not be verified.")
            } }
            override fun onClosed(ws: WebSocket,c: Int,r: String) { app.scope.launchMain { fail("Desktop disconnected.") } }
            override fun onClosing(ws: WebSocket,c:Int,r:String) { ws.close(c,null) }
        })
        watchdog=app.scope.launch {
            val started=SystemClock.elapsedRealtime()
            while (gen==generation) {
                val now=SystemClock.elapsedRealtime()
                if (now-(beatAt.takeIf { authenticated && it>0 } ?: started)>15_000) { fail("Desktop heartbeat expired."); break }
                if (authenticated) {
                    val id=UUID.randomUUID().toString(); ping=id to now
                    send(Frame("device.heartbeat",obj("ping" to id))); app.refresh()
                }
                delay(5000)
            }
        }
    }
    fun current(id: String, gen: Int) = authenticated && peerId==id && revoking!=id && generation==gen
    fun send(f: Frame) = authenticated && (revoking.isEmpty() || f.type=="device.revoke") && socket?.send(wire.encodeToString(f))==true
    fun videoFrame(id:String,jpeg:ByteArray):Boolean {
        if(!authenticated || jpeg.size !in 1..96_000 || (socket?.queueSize()?:Long.MAX_VALUE)>128_000)return false
        return send(Frame("call.video.frame",obj("callId" to id,"jpeg" to android.util.Base64.encodeToString(jpeg,android.util.Base64.NO_WRAP))))
    }
    suspend fun confirmed(f: Frame, timeout: Long): Boolean {
        val result=CompletableDeferred<Boolean>(); acks[f.id]=result
        return try { send(f.copy(ack=true)) && withTimeoutOrNull(timeout) { result.await() }==true } finally { acks.remove(f.id) }
    }
    fun blob(bytes: ByteArray): Boolean {
        if (!authenticated || revoking.isNotEmpty() || bytes.size !in 1..ProtocolManager.BLOB_MAX) return false
        val sha=java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return socket?.send(("PB1".toByteArray()+sha+bytes).toByteString())==true
    }
}
