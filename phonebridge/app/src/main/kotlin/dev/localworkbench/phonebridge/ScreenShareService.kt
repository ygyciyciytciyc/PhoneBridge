package dev.localworkbench.phonebridge

import android.Manifest.permission.RECORD_AUDIO
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.Display
import android.view.WindowManager
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

internal data class ScreenState(val active: Boolean = false, val message: String = "")

class ScreenShareService : Service() {
    private val app get() = application as Bridge
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: ScreenEncoder? = null
    private var audio: ScreenAudio? = null
    private var client: OkHttpClient? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ending = false
    private var proved = false
    private var authenticated = false
    private var attached = false
    private var visible = false
    private var withInput = false
    private var withAudio = false
    private var captureWidth = 0
    private var captureHeight = 0
    private var epoch = 0
    private var peer: Peer? = null
    private var route: ShareRoute? = null
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { end("Phone locked or screen turned off.") }
    }
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() { end("Android ended screen sharing.") }
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (ending || width <= 0 || height <= 0 || width == captureWidth && height == captureHeight) return
            captureWidth = width
            captureHeight = height
            if (attached) configureVideo()
        }
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (visible != isVisible) { visible = isVisible; announce() }
        }
    }
    private fun bounds(): Rect {
        val physical = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return createWindowContext(physical, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            .getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    }
    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun current() = !ending && route != null && app.link.wifi.route == route &&
        app.prefs.value.enabled && app.prefs.value.peer?.id == peer?.id
    internal fun inputAllowed(generation: Int): Boolean {
        if (!current() || !attached || !visible || !withInput || app.screenInput.value == null ||
            epoch != generation || !unlocked()) return false
        val area = bounds()
        return area.width() == captureWidth && area.height() == captureHeight
    }
    internal fun inputDisabled() { withInput = false; announce() }
    private fun announce() {
        if (!attached || ending) return
        epoch++
        val (w, h) = screenVideoSize(captureWidth, captureHeight)
        socket?.send(JSONObject().put("op", "info").put("epoch", epoch).put("width", w).put("height", h)
            .put("input", inputAllowed(epoch)).put("audio", withAudio).toString())
        encoder?.requestKey()
    }
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("screen", "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        app.screenService = this
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end("Screen sharing stopped."); return START_NOT_STICKY }
        if (projection != null || ending) return START_NOT_STICKY
        val open = PendingIntent.getActivity(this, 42, Intent(this, MainActivity::class.java).setAction("dev.localworkbench.phonebridge.SCREEN"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 42, Intent(this, ScreenShareService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "screen").setSmallIcon(R.drawable.ic_desktop)
            .setContentTitle("PhoneBridge screen sharing").setContentText("Sharing with " + (app.prefs.value.peer?.name ?: "paired desktop"))
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, "Stop sharing", stop).build()).build()
        try {
            startForeground(42, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            peer = app.prefs.value.peer
            route = app.link.wifi.route
            require(current() && peer != null && peer?.id == intent?.getStringExtra("peer") && unlocked())
            val grant = requireNotNull(intent?.getParcelableExtra("grant", Intent::class.java))
            withInput = intent.getBooleanExtra("input", false) && app.screenInput.value != null
            withAudio = intent.getBooleanExtra("audio", false) && app.hasPermission(RECORD_AUDIO)
            projection = requireNotNull(getSystemService(android.media.projection.MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, grant)).also { it.registerCallback(callback, main) }
            status("Connecting to " + peer!!.name)
            open(requireNotNull(peer), requireNotNull(route))
            scope.launch {
                while (isActive) {
                    delay(500)
                    if (!current() || !unlocked()) { end("Screen sharing ended when the phone or connection changed."); break }
                }
            }
            main.postDelayed({ if (!authenticated) end("Desktop screen sharing is unavailable. Check the paired desktop connection.") }, 8000)
        } catch (_: Exception) { end("Screen sharing could not start. Check the connection and approve a new session.") }
        return START_NOT_STICKY
    }
    private fun open(desktop: Peer, network: ShareRoute) {
        val http = BridgeSecurity.client(desktop.pin, app.link.wifi.sockets(network))
        client = http
        val url = HttpUrl.Builder().scheme("https").host(requireNotNull(network.host.hostAddress))
            .port(desktop.port).addPathSegment("screen").build()
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                if (text.length > 16384) { main.post { end("Invalid screen control message.") }; return }
                scope.launch {
                    if (ending || socket !== ws) return@launch
                    try {
                        val msg = JSONObject(text)
                        when (msg.getString("op")) {
                            "challenge" -> {
                                require(!proved && current() && msg.getString("desktop") == desktop.id)
                                proved = true
                                val proof = withContext(Dispatchers.IO) { BridgeSecurity.proof(desktop, msg.getString("challenge"), null) }
                                if (current()) ws.send(JSONObject(proof.toString()).put("op", "proof").put("name", Build.MODEL).toString())
                            }
                            "ready" -> {
                                require(proved && !authenticated)
                                authenticated = true
                                status("Open this phone in Remote control on " + desktop.name + ".")
                            }
                            "start" -> {
                                require(authenticated && !attached && current() && unlocked())
                                startMedia()
                            }
                            "sync" -> if (attached) encoder?.requestKey()
                            else -> if (inputAllowed(msg.optInt("epoch", -1))) app.screenInput.value?.applyInput(msg, bounds())
                        }
                    } catch (_: Exception) { end("Screen session could not continue.") }
                }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                main.post { end("The paired desktop connection ended.") }
            }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                main.post { end("Desktop screen window closed.") }
            }
        })
    }
    private fun status(text: String) {
        app.screenState.value = ScreenState(true, text)
        app.refresh()
    }
    private fun startMedia() {
        val area = bounds()
        if (captureWidth == 0) { captureWidth = area.width(); captureHeight = area.height() }
        attached = true
        if (withAudio) {
            audio = runCatching { ScreenAudio(this, requireNotNull(projection), ::send) { main.post { audioFailed() } } }.getOrNull()
            withAudio = audio != null
        }
        configureVideo()
        if (!ending) status("Sharing with " + peer!!.name + if (withAudio) " · Playback audio on" else " · Screen only")
    }
    private fun audioFailed() {
        if (ending) return
        audio?.close(); audio = null
        withAudio = false
        announce()
        status("Screen sharing is active. Playback audio is unavailable.")
    }
    private fun configureVideo() {
        try {
            display?.surface = null
            encoder?.close(); encoder = null
            val (width, height) = screenVideoSize(captureWidth, captureHeight)
            val next = ScreenEncoder(width, height, ::send) { main.post { end("Video encoding stopped.") } }
            encoder = next
            announce()
            val density = resources.configuration.densityDpi
            val existing = display
            if (existing == null) display = requireNotNull(projection?.createVirtualDisplay("PhoneBridge screen",
                width, height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, main))
            else { existing.resize(width, height, density); existing.surface = next.surface }
        } catch (_: Exception) { end("The phone could not encode this screen.") }
    }
    private fun send(type: Char, bytes: ByteArray): Boolean {
        val ws = socket ?: return false
        if (ending || bytes.size !in 1 until 2 * 1024 * 1024 || ws.queueSize() > 384 * 1024) return false
        return ws.send((byteArrayOf(type.code.toByte()) + bytes).toByteString())
    }
    internal fun end(reason: String) {
        if (ending) return
        ending = true
        app.screenState.value = ScreenState(message = reason)
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        app.refresh()
    }
    private fun release() {
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        socket?.cancel(); socket = null
        client?.connectionPool?.evictAll()
        client?.dispatcher?.executorService?.shutdown()
        client = null
        projection?.unregisterCallback(callback)
        display?.release(); display = null
        encoder?.close(); encoder = null
        audio?.close(); audio = null
        projection?.stop(); projection = null
    }
    override fun onDestroy() {
        if (!ending) { ending = true; release(); app.screenState.value = ScreenState(message = "Screen sharing stopped.") }
        unregisterReceiver(screenOff)
        if (app.screenService === this) app.screenService = null
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
