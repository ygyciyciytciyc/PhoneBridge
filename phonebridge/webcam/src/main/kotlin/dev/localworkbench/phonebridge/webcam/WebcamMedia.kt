package dev.localworkbench.phonebridge.webcam

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import kotlinx.coroutines.*
import org.webrtc.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class Codec(val title: String, val mime: String) {
    H264("H.264","video/avc"), H265("HEVC","video/hevc"), AV1("AV1","video/av01")
}
internal data class CaptureOptions(val video: Boolean = true, val audio: Boolean = true, val cameraX: Boolean = true,
    val front: Boolean = false, val size: Size = Size(1280,720), val fps: Int = 30, val mbps: Int = 4, val codec: Codec = Codec.H264)

internal fun supported(info: MediaCodecInfo, c: CaptureOptions): Boolean = runCatching {
    info.isEncoder && info.isHardwareAccelerated && !info.isSoftwareOnly && info.supportedTypes.any { it.equals(c.codec.mime, true) } &&
        info.getCapabilitiesForType(c.codec.mime).videoCapabilities?.let {
            it.areSizeAndRateSupported(c.size.width, c.size.height, c.fps.toDouble()) && it.bitrateRange.contains(c.mbps * 1_000_000)
        } == true
}.getOrDefault(false)

internal fun availableCodecs(c: CaptureOptions): List<Codec> {
    val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
    return Codec.entries.filter { entry -> codecs.any { supported(it,c.copy(codec=entry)) } }
}

private fun directCandidate(line: String, address: String): Boolean {
    val fields = line.removePrefix("a=").trim().split(Regex("\\s+"))
    return fields.size >= 8 && fields[0].startsWith("candidate:") && fields[1] == "1" &&
        fields[2].equals("udp", true) && fields[4] == address && fields[6] == "typ" && fields[7] == "host"
}
private open class SignalingObserver : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(message: String) {}
    override fun onSetFailure(message: String) {}
}

internal class WebcamMedia(private val activity: ComponentActivity, val config: CaptureOptions,
    private val route: DirectRoute, private val remote: String, private val event: (Boolean, String) -> Unit) : AutoCloseable {
    private val own = requireNotNull(route.ip.hostAddress)
    companion object {
        private var initialized = false
        @Synchronized private fun initWebRtc(context: Context) {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .createInitializationOptions())
                initialized = true
            }
        }
    }
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var sender: RtpSender? = null
    private var capturer: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private val tracks = mutableListOf<MediaStreamTrack>()
    private val candidates = CopyOnWriteArrayList<IceCandidate>()
    private val gathered = CompletableDeferred<Unit>()
    @Volatile private var closed = false
    private fun notify(ok: Boolean, message: String) = activity.runOnUiThread { if (!closed) event(ok, message) }

    private val observer = object : PeerConnection.Observer {
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
            when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> notify(true, "Streaming")
                PeerConnection.PeerConnectionState.FAILED -> notify(false, "The direct media connection was lost.")
                else -> Unit
            }
        }
        override fun onIceCandidate(c: IceCandidate) { if (directCandidate(c.sdp,own)) candidates += c }
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(v: Boolean) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onDataChannel(c: DataChannel) { c.close() }
        override fun onRenegotiationNeeded() {}
    }
    suspend fun start(): String {
        check(config.video || config.audio)
        initWebRtc(activity)
        // Wi-Fi Direct groups do not always emit a legacy sticky network broadcast.
        // Describe the authenticated P2P interface using WebRTC’s Wi-Fi Direct network handle.
        val wifi = NetworkChangeDetector.ConnectionType.CONNECTION_WIFI
        val network = NetworkChangeDetector.NetworkInformation(route.iface, wifi,
            NetworkChangeDetector.ConnectionType.CONNECTION_NONE, 0,
            arrayOf(NetworkChangeDetector.IPAddress(route.ip.address)), NetworkChangeDetector.NetworkSlice.NO_SLICE)
        NetworkMonitor.getInstance().setNetworkChangeDetectorFactory { _, _ ->
            object : NetworkChangeDetector {
                override fun getCurrentConnectionType() = wifi
                override fun supportNetworkCallback() = true
                override fun getActiveNetworkList() = listOf(network)
                override fun destroy() {}
            }
        }
        val context = EglBase.create().also { egl = it }
        val encoder = HardwareVideoEncoderFactory(context.eglBaseContext, true, false) { supported(it, config) }
        if (config.video) require(encoder.supportedCodecs.any { it.name.equals(config.codec.name,true) }) {
            "This hardware encoder cannot produce the selected format."
        }
        val f = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder).createPeerConnectionFactory().also { factory = it }
        val rtc = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            disableIPv6OnWifi = true
        }
        val conn = requireNotNull(f.createPeerConnection(rtc,observer)).also { pc = it }
        val sendOnly = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
        if (config.video) {
            val source = f.createVideoSource(false).also { videoSource = it }
            source.adaptOutputFormat(config.size.width,config.size.height,config.fps)
            val texture = requireNotNull(SurfaceTextureHelper.create("WebcamCapture",context.eglBaseContext)).also { helper = it }
            if (config.cameraX) startCameraX(texture, source) else startCamera2(texture, source)
            val track = f.createVideoTrack("camera",source).also { tracks += it }
            val encoding = RtpParameters.Encoding(null,true,null).apply {
                maxBitrateBps = config.mbps*1_000_000; maxFramerate = config.fps
            }
            val tx = conn.addTransceiver(track,RtpTransceiver.RtpTransceiverInit(sendOnly,listOf("webcam"),listOf(encoding)))
            val codecs = f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs.filter { it.name.equals(config.codec.name,true) }
            require(codecs.isNotEmpty()) { "This WebRTC build cannot negotiate ${config.codec.title}." }
            tx.setCodecPreferences(codecs).throwError()
            sender = tx.sender
        }
        if (config.audio) {
            val source = f.createAudioSource(MediaConstraints()).also { audioSource = it }
            val track = f.createAudioTrack("microphone",source).also { tracks += it }
            val tx = conn.addTransceiver(track,RtpTransceiver.RtpTransceiverInit(sendOnly,listOf("webcam")))
            tx.setCodecPreferences(f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs.filter {
                it.name.equals("opus",true)
            }).throwError()
        }
        val offer = suspendCancellableCoroutine { c ->
            conn.createOffer(object : SignalingObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) { if (c.isActive) c.resume(sdp) }
                override fun onCreateFailure(message: String) { if (c.isActive) c.resumeWithException(IllegalStateException("Could not offer the media tracks.")) }
            }, MediaConstraints())
        }
        setDescription(offer,true)
        withTimeoutOrNull(7000) { gathered.await() }
        val raw = conn.localDescription.description
        val out = mutableListOf<String>()
        var mid: String? = null
        fun flush() {
            mid?.let { m -> candidates.filter { it.sdpMid == m }.map { "a="+it.sdp }.distinct().forEach { if (it !in out) out += it } }
        }
        for (line in raw.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }) {
            if (line.startsWith("m=")) { flush(); mid = null }
            if (line.startsWith("a=mid:")) mid = line.substringAfter(':')
            if (line.startsWith("a=candidate:") && !directCandidate(line,own) || line=="a=end-of-candidates") continue
            out += if (line.startsWith("c=IN IP4 ")) "c=IN IP4 $own" else line
        }
        flush()
        require(out.any { it.startsWith("a=candidate:") }) { "WebRTC could not bind the phone’s Wi-Fi Direct interface." }
        return out.joinToString("\r\n",postfix="\r\n")
    }
    suspend fun answer(text: String) {
        val lines = text.lineSequence().map { it.trimEnd() }.toList()
        val addresses = lines.filter { it.startsWith("a=candidate:") }
        require(text.length in 100..96000 && addresses.isNotEmpty() && addresses.all { directCandidate(it, remote) } &&
            lines.none { it=="a=sendrecv" || it=="a=sendonly" || it.startsWith("m=application") } &&
            lines.any { it.startsWith("a=fingerprint:sha-256 ",true) }) { "The desktop did not answer on Wi-Fi Direct." }
        setDescription(SessionDescription(SessionDescription.Type.ANSWER,text),false)
        if (config.video) bitrate(config.mbps)
    }
    private suspend fun setDescription(sdp: SessionDescription, local: Boolean) = suspendCancellableCoroutine<Unit> { c ->
        val cb = object : SignalingObserver() {
            override fun onSetSuccess() { if (c.isActive) c.resume(Unit) }
            override fun onSetFailure(message: String) { if (c.isActive) c.resumeWithException(IllegalStateException("Media negotiation failed: $message")) }
        }
        val conn = requireNotNull(pc)
        if (local) conn.setLocalDescription(cb,sdp) else conn.setRemoteDescription(cb,sdp)
    }
    fun bitrate(mbps: Int) {
        require(mbps in 1..24)
        val tx = sender ?: return
        val p = tx.parameters
        p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        p.encodings.forEach { it.maxBitrateBps = mbps*1_000_000; it.maxFramerate = config.fps }
        check(tx.setParameters(p)) { "The encoder rejected the bitrate." }
        pc?.setBitrate(null,mbps*750_000,mbps*1_000_000)
    }
    private suspend fun startCameraX(texture: SurfaceTextureHelper, source: VideoSource) {
        val future = ProcessCameraProvider.getInstance(activity)
        val cam = withContext(Dispatchers.IO) { future.get(8,java.util.concurrent.TimeUnit.SECONDS) }.also { provider=it }
        val selector = if (config.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val aspect = if (config.size.width * 3 == config.size.height * 4) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val resolution = ResolutionSelector.Builder().setAspectRatioStrategy(aspect).setResolutionStrategy(ResolutionStrategy(config.size,
            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        val useCase = Preview.Builder().setResolutionSelector(resolution).setTargetFrameRate(Range(config.fps,config.fps))
            .setTargetRotation(activity.display?.rotation ?: Surface.ROTATION_0).build().also { preview=it }
        texture.startListening { source.capturerObserver.onFrameCaptured(it) }
        useCase.setSurfaceProvider(activity.mainExecutor) { request ->
            if (closed) { request.willNotProvideSurface(); return@setSurfaceProvider }
            texture.setTextureSize(request.resolution.width,request.resolution.height)
            request.setTransformationInfoListener(activity.mainExecutor) { if (!closed) texture.setFrameRotation(it.rotationDegrees) }
            val surface = Surface(texture.surfaceTexture)
            request.provideSurface(surface,activity.mainExecutor) { surface.release() }
        }
        cam.bindToLifecycle(activity,selector,useCase)
        source.capturerObserver.onCapturerStarted(true)
    }
    private fun startCamera2(texture: SurfaceTextureHelper, source: VideoSource) {
        val enumerator = Camera2Enumerator(activity)
        val camera = enumerator.deviceNames.firstOrNull { if (config.front) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
            ?: error("The selected camera is unavailable.")
        val capture = requireNotNull(enumerator.createCapturer(camera,object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(s: String) = notify(false,"Camera2 could not capture video.")
            override fun onCameraDisconnected() = notify(false,"The camera disconnected.")
            override fun onCameraFreezed(s: String) = notify(false,"The camera stopped delivering frames.")
            override fun onCameraOpening(s: String) {}
            override fun onFirstFrameAvailable() {}
            override fun onCameraClosed() {}
        })).also { capturer=it }
        capture.initialize(texture,activity,source.capturerObserver)
        capture.startCapture(config.size.width,config.size.height,config.fps)
    }
    override fun close() {
        if (closed) return
        closed=true; gathered.cancel()
        preview?.let { provider?.unbind(it); helper?.stopListening(); videoSource?.capturerObserver?.onCapturerStopped() }
        capturer?.let { runCatching { it.stopCapture() }; it.dispose() }
        pc?.close(); pc?.dispose()
        tracks.forEach { it.dispose() }; videoSource?.dispose(); audioSource?.dispose()
        helper?.dispose(); factory?.dispose(); egl?.release()
    }
}
