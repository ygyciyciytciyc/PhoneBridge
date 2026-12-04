package dev.localworkbench.phonebridge.webcam

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.util.Size
import android.view.WindowManager
import androidx.core.content.edit
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject

class WebcamActivity : ComponentActivity() {
    internal var options by mutableStateOf(CaptureOptions())
    internal var stage by mutableStateOf("Ready")
    internal var message by mutableStateOf("")
    internal var invitation by mutableStateOf("")
    internal var code by mutableStateOf("")
    internal var address by mutableStateOf("")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: Job? = null
    private var group: DirectGroup? = null
    @Volatile private var signaling: Signaling? = null
    private var media: WebcamMedia? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (needed().all { p -> checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED }) begin()
        else message = "Allow the selected inputs and Nearby devices to start."
    }
    private fun needed() = buildList {
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT>=37) add("android.permission.ACCESS_LOCAL_NETWORK")
        if (options.video) add(Manifest.permission.CAMERA)
        if (options.audio) add(Manifest.permission.RECORD_AUDIO)
    }
    internal fun startFromUi() {
        if (needed().any { checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }) permissions.launch(needed().toTypedArray())
        else begin()
    }
    internal fun begin() {
        if (session != null || !options.video && !options.audio) return
        val capture=options
        message=""; stage="Starting Wi-Fi Direct"
        val secret=randomHex(12)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        session = scope.launch(start=CoroutineStart.LAZY) {
            var paired = false
            try {
                val wifi=DirectGroup(this@WebcamActivity).also { group=it }
                val route=wifi.prepare(secret)
                val signal=withContext(Dispatchers.IO) { Signaling(route,secret).also { signaling=it } }
                code=secret.uppercase().chunked(4).joinToString("-"); invitation=route.invitation(secret)
                address=requireNotNull(route.ip.hostAddress); stage="Waiting for desktop"
                message=if (route.ssid == groupName(secret) && route.pass == proof(secret, "wifi").take(32)) "Enter this code in PhoneBridge Webcam on Linux."
                    else "An existing Wi-Fi Direct group is active. Use Copy connection details, or enter the code on a desktop already in the group."
                val remote=withContext(Dispatchers.IO) { signal.authenticate() }
                paired = true
                code=""; invitation=""; stage="Connecting"; message=""
                val stream=WebcamMedia(this@WebcamActivity,capture,route,remote) { ok, text ->
                    if (ok) stage=text else stopSession(text)
                }.also { media=it }
                val offer=withTimeout(22000) { stream.start() }
                val answer=withContext(Dispatchers.IO) {
                    signal.send(JSONObject().put("offer",offer).put("codec",capture.codec.name).put("video",capture.video)
                        .put("audio",capture.audio).put("fps",capture.fps)
                        .put("width",capture.size.width).put("height",capture.size.height))
                    signal.read().getString("answer")
                }
                stream.answer(answer)
                withContext(Dispatchers.IO) {
                    while (isActive) {
                        val p=signal.read()
                        if (p.optBoolean("stop")) break
                        require(p.optBoolean("ping"))
                        signal.send(JSONObject().put("alive",true))
                    }
                }
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) message="The direct connection timed out."
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                message=e.localizedMessage?.take(160) ?: "The desktop disconnected."
                if (paired) withContext(Dispatchers.IO) {
                    runCatching { signaling?.send(JSONObject().put("error", message)) }
                }
            } finally {
                stage = "Stopping"
                code = ""; invitation = ""; address = ""
                try {
                    signaling?.close()
                    media?.close()
                } finally {
                    signaling = null
                    media = null
                    withContext(NonCancellable) {
                        runCatching { group?.release() }.onFailure { message = "Android could not release the webcam group." }
                    }
                    group = null
                    stage = "Ready"
                    session = null
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        session?.start()
    }
    internal fun stopSession(reason: String="") {
        message=reason
        session?.cancel()
        signaling?.close()
    }
    internal fun setVideoBitrate(mbps: Int) {
        media?.bitrate(mbps)
        options = options.copy(mbps = mbps)
    }
    private fun copyInvite() {
        val clip=ClipData.newPlainText("PhoneBridge Webcam",invitation)
        clip.description.extras=PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }
    override fun onStop() { super.onStop(); if (!isChangingConfigurations && session!=null) stopSession() }
    override fun onDestroy() { stopSession(); scope.cancel(); super.onDestroy() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pref=getSharedPreferences("capture",MODE_PRIVATE)
        options=CaptureOptions(video=pref.getBoolean("video",true),audio=pref.getBoolean("audio",true),
            cameraX=pref.getBoolean("x",true),front=pref.getBoolean("front",false),
            size=Size(pref.getInt("width",1280),pref.getInt("height",720)),fps=pref.getInt("fps",30),
            mbps=pref.getInt("mbps",4),codec=Codec.entries.firstOrNull { it.name==pref.getString("codec","H264") } ?: Codec.H264)
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=Color(0xff91e5ce),onPrimary=Color(0xff00382f),
                background=Color(0xff101615),surface=Color(0xff101615),surfaceContainer=Color(0xff1c2826))) {
                val c=options
                val idle=stage=="Ready"
                val encoders=remember(c.size,c.fps,c.mbps) { availableCodecs(c) }
                LaunchedEffect(encoders) { if (idle && c.codec !in encoders && encoders.isNotEmpty()) options=c.copy(codec=encoders.first()) }
                LaunchedEffect(c) {
                    pref.edit {
                        putBoolean("video",c.video).putBoolean("audio",c.audio).putBoolean("x",c.cameraX)
                        .putBoolean("front",c.front).putInt("width",c.size.width).putInt("height",c.size.height)
                        .putInt("fps",c.fps).putInt("mbps",c.mbps).putString("codec",c.codec.name)
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text("Wireless webcam",style=MaterialTheme.typography.headlineLarge)
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                Text(stage,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary)
                                if(message.isNotEmpty()) Text(message)
                                if(code.isNotEmpty()) {
                                    Text(code,style=MaterialTheme.typography.titleMedium)
                                    Text("Phone address  $address",style=MaterialTheme.typography.bodySmall)
                                    OutlinedButton(onClick=::copyInvite) { Text("Copy connection details") }
                                } else if(idle && message.isEmpty()) Text("Send live inputs to your Linux desktop over Wi-Fi Direct. Keep this app open while streaming.")
                            }
                        }
                        Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            FilterChip(c.video,{ options=c.copy(video=!c.video) }, { Text("Camera") },enabled=idle && (c.audio || !c.video))
                            FilterChip(c.audio,{ options=c.copy(audio=!c.audio) }, { Text("Microphone") },enabled=idle && (c.video || !c.audio))
                        }
                        if(c.video) {
                            Choice("Camera",listOf("Rear","Front"),if(c.front) "Front" else "Rear",idle) { options=c.copy(front=it=="Front") }
                            Choice("Capture API",listOf("CameraX","Camera2"),if(c.cameraX) "CameraX" else "Camera2",idle) { options=c.copy(cameraX=it=="CameraX") }
                            val sizes=listOf(Size(640,480),Size(1280,720),Size(1920,1080),Size(3840,2160))
                            Choice("Resolution",sizes,c.size,idle,{ "${it.width} × ${it.height}" }) { options=c.copy(size=it) }
                            Choice("Frame rate",listOf(15,24,30,60),c.fps,idle,{ "$it fps" }) { options=c.copy(fps=it) }
                            Choice("Hardware encoder",encoders,c.codec,idle && encoders.isNotEmpty(),{ it.title }) { options=c.copy(codec=it) }
                            if(encoders.isEmpty()) Text("No hardware encoder supports these settings.")
                            Choice("Video bitrate",listOf(1,2,4,8,12,16,24),c.mbps,idle || stage=="Streaming",{ "$it Mbit/s" }) {
                                runCatching { setVideoBitrate(it) }.onFailure { message="The encoder rejected this bitrate." }
                            }
                        }
                        Button(onClick={ if(idle) startFromUi() else stopSession() },
                            enabled=!idle || (c.video && c.codec in encoders || !c.video && c.audio),modifier=Modifier.fillMaxWidth()) {
                            Text(if(idle) "Start session" else "Stop session")
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun <T> Choice(label: String, values: List<T>, selected: T, enabled: Boolean,
    display: (T)->String={ it.toString() }, choose:(T)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
        Text(label,style=MaterialTheme.typography.bodyLarge)
        Box {
            OutlinedButton(onClick={ expanded=true },enabled=enabled) { Text(display(selected)) }
            DropdownMenu(expanded,{expanded=false}) {
                values.forEach { v -> DropdownMenuItem(text={Text(display(v))},onClick={expanded=false;choose(v)}) }
            }
        }
    }
}
