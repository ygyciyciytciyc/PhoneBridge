package dev.localworkbench.phonebridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.NetworkInterface
import java.util.Collections
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.webrtc.*
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class LocationNetwork { AUTOMATIC, WIFI, CELLULAR }

/** Data-only DTLS/SCTP. SDP is authenticated by the NFC/Wi-Fi handoff or the saved pair key. */
class LocationPeer(context: Context, private val scope: CoroutineScope,
    private val open: ()->Unit, private val incoming: (JsonObject)->Unit, private val lost: ()->Unit,
    private val interrupted: ()->Unit = {}, private val network:LocationNetwork=LocationNetwork.AUTOMATIC,
    private val label:String="phonebridge-location-v1",private val binary:((ByteArray)->Unit)?=null) : AutoCloseable {
    companion object {
        private val factories=mutableMapOf<LocationNetwork,PeerConnectionFactory>()
        @Synchronized private fun factory(context: Context,network:LocationNetwork): PeerConnectionFactory {
            factories[network]?.let { return it }
            if(factories.isEmpty())PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions())
            val options=PeerConnectionFactory.Options()
            if(network!=LocationNetwork.AUTOMATIC) {
                val wifi=PeerConnectionFactory.Options.ADAPTER_TYPE_WIFI;val cell=PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR
                options.networkIgnoreMask=PeerConnectionFactory.Options.ADAPTER_TYPE_ETHERNET or PeerConnectionFactory.Options.ADAPTER_TYPE_VPN or
                    PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK or PeerConnectionFactory.Options.ADAPTER_TYPE_ANY or (if(network==LocationNetwork.WIFI)cell else wifi)
            }
            return PeerConnectionFactory.builder().setOptions(options).createPeerConnectionFactory().also { factories[network]=it }
        }
        fun checkSdp(sdp:String) {
            require(sdp.length in 100..45_000 && sdp.lineSequence().count { it.startsWith("m=") } == 1 &&
                sdp.lineSequence().any { it.startsWith("m=application ") } && sdp.contains("a=fingerprint:sha-256 ",true) &&
                !sdp.contains(" typ relay"))
        }
    }
    // Never exchange addresses of the temporary Wi-Fi Direct handoff. Ordinary Wi-Fi and cellular remain eligible.
    private val excluded=mutableSetOf<String>()
    fun exclude(route:ShareRoute) {
        listOf(route.local,route.host).mapNotNullTo(excluded) { it.hostAddress?.substringBefore('%') }
        runCatching { NetworkInterface.getByName(route.iface)?.let { nic ->
            Collections.list(nic.inetAddresses).mapNotNullTo(excluded) { it.hostAddress?.substringBefore('%') }
        } }
    }
    private val connectivity=context.getSystemService(ConnectivityManager::class.java)
    private val cellReady=CompletableDeferred<Unit>()
    private val cell=object:ConnectivityManager.NetworkCallback() {
        override fun onAvailable(value:android.net.Network) { cellReady.complete(Unit) }
    }
    private fun allowedCandidate(line:String):Boolean {
        val fields=line.trim().split(Regex("\\s+"));val related=fields.indexOf("raddr")
        return line.length in 12..1600 && !line.contains(" typ relay") && fields.getOrNull(4)?.substringBefore('%') !in excluded &&
            (related<0 || fields.getOrNull(related+1)?.substringBefore('%') !in excluded)
    }
    private val pendingRoutes=linkedMapOf<String,String>()
    private val peerRoutes=mutableSetOf<String>()
    private fun flushRoutes() {
        val iter=pendingRoutes.iterator()
        while(iter.hasNext()) { val (line,mid)=iter.next()
            if(!allowedCandidate(line) || send(obj("op" to "ice","mid" to mid,"candidate" to line)))iter.remove()
        }
    }
    // Make cellular candidates available for a Wi-Fi-to-mobile handover without changing any system route.
    private val cellularRequested=network!=LocationNetwork.WIFI && runCatching {
        connectivity.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),cell); true
    }.getOrDefault(false)
    @Volatile private var closed=false
    @Volatile private var channel:DataChannel?=null
    private val gathered=CompletableDeferred<Unit>()
    private val candidates=java.util.concurrent.CopyOnWriteArrayList<String>()
    private val firstCandidate=CompletableDeferred<Unit>()
    private fun dispatch(block:()->Unit) { scope.launch(Dispatchers.Main) { if(!closed) block() } }
    private val observer=object:PeerConnection.Observer {
        override fun onSignalingChange(state:PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state:PeerConnection.IceConnectionState) {
            when(state) {
                PeerConnection.IceConnectionState.FAILED -> dispatch(lost)
                PeerConnection.IceConnectionState.DISCONNECTED -> dispatch(interrupted)
                PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED -> dispatch { if(channel?.state()==DataChannel.State.OPEN)open() }
                else -> Unit
            }
        }
        override fun onIceConnectionReceivingChange(value:Boolean) {}
        override fun onIceGatheringChange(state:PeerConnection.IceGatheringState) {
            if(state==PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onIceCandidate(candidate:IceCandidate) {
            if(candidate.sdpMLineIndex==0 && candidate.sdp.startsWith("candidate:") && candidates.size<96) {
                val line=candidate.sdp.trim()
                if(candidates.addIfAbsent("a="+line))dispatch {
                    if(allowedCandidate(line) && pendingRoutes.size<64) { pendingRoutes[line]=candidate.sdpMid ?: "0";flushRoutes() }
                }
                firstCandidate.complete(Unit)
            }
        }
        override fun onIceCandidatesRemoved(candidates:Array<out IceCandidate>) {}
        override fun onAddStream(stream:MediaStream) {}
        override fun onRemoveStream(stream:MediaStream) {}
        override fun onDataChannel(value:DataChannel) { dispatch { attach(value) } }
        override fun onRenegotiationNeeded() {}
    }
    private val pc = requireNotNull(factory(context,network).createPeerConnection(PeerConnection.RTCConfiguration(listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
    )).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN
        continualGatheringPolicy=PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY },observer))
    private fun attach(value:DataChannel) {
        if(channel!=null || value.label()!=label) { value.close();value.dispose();return }
        channel=value
        value.registerObserver(object:DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount:Long) {}
            override fun onStateChange() = dispatch {
                when(value.state()) { DataChannel.State.OPEN -> {open();flushRoutes()}; DataChannel.State.CLOSED -> lost(); else -> Unit }
            }
            override fun onMessage(buffer:DataChannel.Buffer) {
                val data=buffer.data
                if(buffer.binary){
                    if(binary!=null && data.remaining() in 1..16384)binary.invoke(ByteArray(data.remaining()).also(data::get))
                    return
                }
                if(data.remaining() !in 1..(if(label=="pb-files-control-1")65536 else 8192))return
                val raw=ByteArray(data.remaining()).also(data::get)
                val message=runCatching { wire.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrNull() ?: return
                dispatch {
                    if(message.s("op")!="ice")incoming(message)
                    else { val line=message.s("candidate");val mid=message.s("mid")
                        if(mid in setOf("0","data") && line.startsWith("candidate:") && !line.contains('\n') && !line.contains('\r') &&
                            allowedCandidate(line) && peerRoutes.size<96 && peerRoutes.add(line))
                            pc.addIceCandidate(IceCandidate(mid,0,line))
                    }
                }
            }
        })
        if(value.state()==DataChannel.State.OPEN){open();flushRoutes()}
    }
    /** Return transport and candidate types only. Do not retain IP addresses, ports or SDP. */
    private suspend fun <T> selectedPath(read: (org.webrtc.RTCStats, org.webrtc.RTCStats?) -> T?): T? = withTimeoutOrNull(2500) {
        suspendCancellableCoroutine { wait -> pc.getStats { report ->
            val rows=report.statsMap
            val selected=rows.values.firstOrNull { it.type=="transport" }?.members?.get("selectedCandidatePairId")?.toString()?.let(rows::get)
                ?:rows.values.firstOrNull { it.type=="candidate-pair" && it.members["state"]=="succeeded" && it.members["nominated"]==true }
            val local=selected?.members?.get("localCandidateId")?.toString()?.let(rows::get)
            if(wait.isActive)wait.resume(selected?.let { read(it, local) })
        } }
    }
    suspend fun pathTypes(): Pair<String,String>? = selectedPath { _, local ->
        local?.let { (it.members["networkType"]?.toString() ?: "unknown") to (it.members["candidateType"]?.toString() ?: "unknown") }
    }
    suspend fun roundTripMicros(): Long? = selectedPath { pair, _ ->
        (pair.members["currentRoundTripTime"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1_000_000).toLong() }
    }
    @Synchronized fun sendBinary(bytes:ByteArray,off:Int,n:Int):Boolean {
        val ch=channel ?:return false
        if(closed || binary==null || n !in 1..16384 || ch.state()!=DataChannel.State.OPEN || ch.bufferedAmount()>262144)return false
        return ch.send(DataChannel.Buffer(ByteBuffer.wrap(bytes,off,n).slice(),true))
    }
    @Synchronized fun send(message:JsonObject):Boolean {
        val ch=channel ?: return false
        if(closed || ch.state()!=DataChannel.State.OPEN || ch.bufferedAmount()>65_536) return false
        return ch.send(DataChannel.Buffer(ByteBuffer.wrap(message.toString().toByteArray()),false))
    }
    private suspend fun create(offer:Boolean):SessionDescription = suspendCancellableCoroutine { wait ->
        val callback=object:EmptySdp() {
            override fun onCreateSuccess(value:SessionDescription) { if(wait.isActive) wait.resume(value) }
            override fun onCreateFailure(reason:String) { if(wait.isActive) wait.resumeWithException(IllegalStateException("Could not prepare direct connection")) }
        }
        if(offer) pc.createOffer(callback,MediaConstraints()) else pc.createAnswer(callback,MediaConstraints())
    }
    private suspend fun set(value:SessionDescription,local:Boolean):Unit=suspendCancellableCoroutine { wait ->
        val callback=object:EmptySdp() {
            override fun onSetSuccess() { if(wait.isActive)wait.resume(Unit) }
            override fun onSetFailure(reason:String) { if(wait.isActive)wait.resumeWithException(IllegalStateException("Connection details were rejected")) }
        }
        if(local) pc.setLocalDescription(callback,value) else pc.setRemoteDescription(callback,value)
    }
    suspend fun offer():String {
        attach(requireNotNull(pc.createDataChannel(label,DataChannel.Init())))
        return local(true)
    }
    suspend fun answer(sdp:String):String { checkSdp(sdp);set(SessionDescription(SessionDescription.Type.OFFER,sdp),false);return local(false) }
    suspend fun finish(sdp:String) { checkSdp(sdp);set(SessionDescription(SessionDescription.Type.ANSWER,sdp),false) }
    private suspend fun local(offer:Boolean):String {
        runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces()).filter { it.name.contains("p2p",true) || it.name.startsWith("swlan") }
                .forEach { nic -> Collections.list(nic.inetAddresses).mapNotNullTo(excluded) { it.hostAddress?.substringBefore('%') } }
        }
        if(network==LocationNetwork.CELLULAR) {
            require(cellularRequested && withTimeoutOrNull(12_000){cellReady.await();true}==true) { "Android did not make mobile data available" }
            delay(350)
        } else if(cellularRequested)withTimeoutOrNull(1400){cellReady.await()}
        set(create(offer),true)
        withTimeoutOrNull(8500) { gathered.await() }
        check(!closed)
        // Some native WebRTC builds expose gathered candidates only through the observer.
        withTimeoutOrNull(3500) { firstCandidate.await() }
        val original=pc.localDescription.description.lineSequence().filter { it.isNotBlank() && it!="a=end-of-candidates" }.toList()
        val sdp=(original+candidates.toList()).distinct().filter { !it.startsWith("a=candidate:") || allowedCandidate(it) }.joinToString("\r\n").trimEnd()+"\r\n"
        return sdp.also { checkSdp(it); require(it.contains("a=candidate:")) { "No Internet network available outside Wi-Fi Direct" } }
    }
    @Synchronized override fun close() {
        if(closed)return
        closed=true;cellReady.cancel();pendingRoutes.clear();peerRoutes.clear();gathered.cancel();firstCandidate.cancel();if(cellularRequested)runCatching { connectivity.unregisterNetworkCallback(cell) }
        channel?.let { it.unregisterObserver();it.close();it.dispose() };channel=null
        pc.close();pc.dispose()
    }
    private open class EmptySdp:SdpObserver {
        override fun onCreateSuccess(value:SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(reason:String) {}
        override fun onSetFailure(reason:String) {}
    }
}
