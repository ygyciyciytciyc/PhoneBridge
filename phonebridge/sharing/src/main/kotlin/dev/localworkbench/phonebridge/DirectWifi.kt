package dev.localworkbench.phonebridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.net.MacAddress
import android.os.Build
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import android.net.ConnectivityManager
import android.net.wifi.ScanResult
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import java.net.*
import javax.net.SocketFactory

/** Only a negotiated Wi-Fi Direct group can supply the source and destination of a bridge socket. */
@SuppressLint("MissingPermission")
class DirectWifi(private val app: SharingApplication, private val changed: (Boolean) -> Unit) {
    companion object {
        const val HOST = "10.77.42.1"
        const val PREFIX = 29
        fun clientAddress(address: String, prefix: Int) =
            prefix == PREFIX && address in (2..6).map { "10.77.42.$it" }
        fun generation(standard: Int, mhz: Int) = when (standard) {
            ScanResult.WIFI_STANDARD_11BE -> "Wi-Fi 7"
            ScanResult.WIFI_STANDARD_11AX -> if (mhz >= 5925) "Wi-Fi 6E" else "Wi-Fi 6"
            ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5"
            ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4"
            else -> "Wi-Fi"
        }
    }

    private val manager = app.getSystemService(WifiP2pManager::class.java)
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false
    private var revision = 0L
    private var target = ""
    private var peerKey = ""
    private var nextTry = 0L
    private var nextDiscovery = 0L
    private var negotiating = false
    // Both endpoints can initiate a normal WPS negotiation. Some peers ignore an
    // incoming GO request in the passive authorization state, so try both modes.
    private var attempt = 0
    private var authorizedUntil = 0L
    private var inviteUntil = 0L
    val authorizedDesktop get() = if (registered && !fileGroup && route==null && peerKey.isNotEmpty() &&
        ((negotiating && SystemClock.elapsedRealtime()<authorizedUntil) || SystemClock.elapsedRealtime()<inviteUntil)) "pc/"+peerKey else null
    private var fileGroup = false
    private val choices = app.getSharedPreferences("desktop-p2p", Context.MODE_PRIVATE)
    val peers = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val message = MutableStateFlow("")
    @Volatile var route: ShareRoute? = null
        private set
    var frequency = 0
        private set
    val radio get() = if (route != null) "Wi-Fi Direct" else ""
    private val refresh = Runnable { inspect() }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> readPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                    if (info?.groupFormed == false) { revision++; publish(null, 0) }
                    inspect()
                }
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> inspect()
            }
        }
    }
    private fun permitted() = app.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED

    fun start(id: String = "") {
        if (id.isNotEmpty() && id != peerKey) {
            val initialChoice = if (peerKey.isEmpty()) target else ""
            peerKey = id
            target = choices.getString(id, initialChoice).orEmpty()
        }
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }
            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            registered = true
        }
        inspect()
    }

    fun stop() {
        revision++
        main.removeCallbacks(refresh)
        if (registered) app.unregisterReceiver(receiver)
        registered = false
        channel?.close()
        channel = null
        peerKey = ""; target = ""; nextTry = 0; nextDiscovery = 0; negotiating = false; authorizedUntil=0; inviteUntil=0; attempt=0
        peers.value = emptyList()
        publish(null, 0)
    }

    private fun currentChannel(): WifiP2pManager.Channel? {
        if (!registered || !permitted() || manager == null) return null
        return channel ?: manager.initialize(app, Looper.getMainLooper()) {
            channel = null
            revision++
            publish(null, 0)
            schedule(1500)
        }?.also { channel = it }
    }

    private fun schedule(ms: Long) {
        main.removeCallbacks(refresh)
        if (registered) main.postDelayed(refresh, ms)
    }

    fun discover() {
        if (fileGroup || app.sharing.ui.value.busy) { message.value = "File transfer is using Wi-Fi Direct"; return }
        start()
        val c = currentChannel() ?: run { message.value = "Allow Nearby devices and turn on Wi-Fi"; return }
        nextDiscovery = SystemClock.elapsedRealtime() + 12000
        manager.discoverPeers(c, listener("Searching for Wi-Fi Direct devices") { readPeers() })
    }

    private fun readPeers() {
        val c = currentChannel() ?: return
        manager.requestPeers(c) { list ->
            if (channel !== c) return@requestPeers
            peers.value = list.deviceList.filter { "02:00:00:00:00:00" != it.deviceAddress && it.deviceAddress.isNotBlank() }
                .sortedBy { it.deviceName }
            if (route == null && !fileGroup && !app.sharing.fileRadioInUse &&
                SystemClock.elapsedRealtime() >= nextTry && peers.value.any { it.deviceAddress.equals(target, true) }) schedule(50)
        }
    }

    fun connect(peer: WifiP2pDevice) {
        if (fileGroup || app.sharing.ui.value.busy) { message.value = "File transfer is using Wi-Fi Direct"; return }
        if (route != null) { message.value = "Disconnect the current Wi-Fi Direct group first"; return }
        if (target.equals(peer.deviceAddress, true) && negotiating && SystemClock.elapsedRealtime() < nextTry) return
        target = peer.deviceAddress
        if (peerKey.isNotEmpty()) choices.edit().putString(peerKey, target).apply()
        negotiate()
    }

    fun remember(id: String) {
        if (target.isNotEmpty()) choices.edit().putString(id, target).apply()
        peerKey = id
    }

    fun requestSavedDesktop(id: String) {
        start(id)
        if (target.isBlank() || fileGroup || app.sharing.fileRadioInUse) return
        attempt = 0
        val c=currentChannel()
        if (c!=null && route==null && app.sharing.bluetoothPermitted && app.prefs.value.bluetoothDiscovery!=BluetoothDiscovery.OFF) {
            // A user selected this desktop. Let NetworkManager initiate first while
            // Samsung is listening, instead of crossing two simultaneous negotiations.
            val until=SystemClock.elapsedRealtime()+40_000
            inviteUntil=until;nextTry=until;authorizedUntil=0
            fun listenForDesktop() {
                if(channel!==c || route!=null || inviteUntil!=until)return
                negotiating=false
                manager.discoverPeers(c,listener("Waiting for the saved desktop’s Wi-Fi Direct invitation"){readPeers()})
                app.sharing.refresh()
            }
            if(negotiating)manager.requestGroupInfo(c){g->
                if(g==null && channel===c && inviteUntil==until)manager.cancelConnect(c,object:WifiP2pManager.ActionListener{
                    override fun onSuccess()=listenForDesktop()
                    override fun onFailure(reason:Int)=listenForDesktop()
                })
            } else listenForDesktop()
            return
        }
        if (!negotiating) nextTry = 0
        readPeers()
        schedule(100)
    }

    private fun negotiate() {
        val c = currentChannel() ?: return
        val now = SystemClock.elapsedRealtime()
        if (negotiating) {
            if (now < nextTry) return
            // Only expire our own outstanding request, after inspect confirmed there is no group.
            negotiating = false
            nextTry = now + 1200
            manager.cancelConnect(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { schedule(1300) }
                override fun onFailure(reason: Int) { schedule(1300) }
            })
            return
        }
        val saved = app.prefs.value.peers.firstOrNull { it.id == peerKey }
        authorizedUntil=0
        val key = saved?.let { runCatching { ShareKeys.raw(it.discoveryKey) }.getOrNull() }?.takeIf { it.size == 32 }
        val mode=attempt
        attempt=(attempt+1)%3
        val provisioned = key!=null && mode==2
        val passive = mode==1 && Build.VERSION.SDK_INT>=36
        nextTry = now + if (provisioned) 22_000 else 45_000
        negotiating = true
        @Suppress("DEPRECATION")
        val base = if (provisioned) {
            val secret = requireNotNull(key)
            val slug = ShareKeys.mac(secret,"desktop/group/ssid").hexShare().take(14).uppercase()
            WifiP2pConfig.Builder().setDeviceAddress(MacAddress.fromString(target))
                .setNetworkName("DIRECT-"+slug.take(2)+"-PBPC"+slug.drop(2))
                .setPassphrase(b64(ShareKeys.mac(secret,"desktop/group/psk"))).enablePersistentMode(false).build()
        } else if (passive && Build.VERSION.SDK_INT>=36) WifiP2pConfig.Builder()
            .setDeviceAddress(MacAddress.fromString(target)).setAuthorizeConnectionFromPeerEnabled(true).enablePersistentMode(false).build()
            else WifiP2pConfig.Builder().setDeviceAddress(MacAddress.fromString(target)).enablePersistentMode(false).build()
        val config = base.apply {
            deviceAddress = target
            groupOwnerIntent = 0
            wps.setup = WpsInfo.PBC
        }
        manager.connect(c, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!provisioned && saved!=null && peerKey==saved.id && channel===c) {
                    authorizedUntil=nextTry-5000
                    app.sharing.refresh()
                }
                message.value = if (provisioned) "Joining the saved desktop’s Wi-Fi Direct group" else "Waiting for the desktop to accept the Wi-Fi Direct connection"
                android.util.Log.i("PhoneBridgeP2p", if (provisioned) "Joining saved desktop owner" else if(passive) "Paired desktop negotiation authorized" else "Requested paired desktop negotiation")
            }
            override fun onFailure(reason: Int) {
                negotiating = false
                nextTry = SystemClock.elapsedRealtime() + if (reason == WifiP2pManager.BUSY) 4000 else 10000
                message.value = "Wi-Fi Direct negotiation will retry"
                android.util.Log.i("PhoneBridgeP2p", "Paired desktop negotiation result " + reason)
            }
        })
    }

    private fun listener(success: String, after: () -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { message.value = success; after() }
        override fun onFailure(reason: Int) {
            message.value = if (reason == WifiP2pManager.BUSY) "Wi-Fi Direct is busy. Try again shortly."
                else "Wi-Fi Direct request failed ($reason)"
        }
    }

    private suspend fun group(c: WifiP2pManager.Channel): WifiP2pGroup? = withTimeout(3000) {
        suspendCancellableCoroutine { wait -> manager.requestGroupInfo(c) { if(wait.isActive) wait.resume(it) } }
    }

    /** Give a sender-hosted file transfer exclusive use of the shared P2P radio. */
    suspend fun yieldToFiles() {
        fileGroup = true
        revision++
        val c = currentChannel() ?: return
        val current = group(c)
        val ourGroup = current != null && !current.isGroupOwner && target.isNotBlank() &&
            target.equals(current.owner?.deviceAddress, true)
        val pending = current == null && negotiating
        if (!ourGroup && !pending) return
        val result = withTimeout(4000) {
            suspendCancellableCoroutine { wait ->
                val callback = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { if(wait.isActive) wait.resume(true) }
                    override fun onFailure(reason: Int) { if(wait.isActive) wait.resume(false) }
                }
                if (ourGroup) manager.removeGroup(c, callback) else manager.cancelConnect(c, callback)
            }
        }
        negotiating = false
        if (ourGroup) {
            check(result || group(c) == null) { "Could not release the desktop Wi-Fi Direct group" }
            withTimeout(7000) { while (group(c)?.owner?.deviceAddress.equals(target, true)) delay(150) }
            publish(null, 0)
        }
    }

    fun filesFinished() {
        fileGroup = false
        authorizedUntil=0;inviteUntil=0
        attempt=0
        nextTry = 0
        nextDiscovery = 0
        if (registered) schedule(1000)
    }

    private fun inspect() {
        schedule(4000)
        if (fileGroup) return
        val c = currentChannel() ?: run { publish(null, 0); return }
        val stamp = ++revision
        manager.requestGroupInfo(c) { group ->
            if (channel !== c || stamp != revision) return@requestGroupInfo
            if (group == null || group.isGroupOwner ||
                (target.isNotEmpty() && !target.equals(group.owner?.deviceAddress, true))) {
                publish(null, 0)
                if (group == null && target.isNotEmpty() &&
                    SystemClock.elapsedRealtime() >= nextTry && !app.sharing.fileRadioInUse) {
                    if (negotiating || peers.value.any { it.deviceAddress.equals(target, true) }) negotiate()
                    else if (app.sharing.nearbyDiscovery) readPeers()
                    else if (SystemClock.elapsedRealtime() >= nextDiscovery) {
                        nextDiscovery = SystemClock.elapsedRealtime() + 12000
                        manager.discoverPeers(c, listener("Looking for the paired desktop") { readPeers() })
                    }
                }
                return@requestGroupInfo
            }
            manager.requestConnectionInfo(c) { info ->
                if (channel !== c || stamp != revision) return@requestConnectionInfo
                val host = info?.groupOwnerAddress as? Inet4Address
                val iface = group.`interface`
                val local = runCatching { NetworkInterface.getByName(iface)?.interfaceAddresses?.singleOrNull {
                    clientAddress(it.address.hostAddress.orEmpty(), it.networkPrefixLength.toInt())
                }?.address }.getOrNull()
                val link = if (info?.groupFormed == true && !info.isGroupOwner &&
                    host?.hostAddress == HOST && local != null) ShareRoute(false, iface, local, host) else null
                publish(link, group.frequency)
            }
        }
    }

    private fun publish(selected: ShareRoute?, mhz: Int) {
        val switched = route != selected
        if (!switched && frequency == mhz) return
        route = selected; frequency = mhz
        if (selected != null) { negotiating = false; inviteUntil=0; message.value = "Connected over Wi-Fi Direct" }
        changed(switched)
    }

    /** Android also supports local-only P2P groups without a ConnectivityManager Network. */
    fun sockets(selected: ShareRoute): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket {
            if (route != selected) throw IOException("Wi-Fi Direct group changed")
            val socket = Socket()
            try {
                @Suppress("DEPRECATION")
                cm.allNetworks.firstOrNull { cm.getLinkProperties(it)?.interfaceName == selected.iface }?.bindSocket(socket)
                socket.bind(InetSocketAddress(selected.local, 0))
                return socket
            } catch (e: Exception) { socket.close(); throw e }
        }
        private fun open(address: InetAddress, port: Int): Socket {
            if (address != selected.host) throw IOException("Destination is outside the Wi-Fi Direct group")
            val socket = createSocket()
            try { socket.connect(InetSocketAddress(address, port)); return socket }
            catch (e: Exception) { socket.close(); throw e }
        }
        override fun createSocket(host: String, port: Int) = open(InetAddress.getByName(host), port)
        override fun createSocket(host: InetAddress, port: Int) = open(host, port)
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
            createSocket(InetAddress.getByName(host), port, local, localPort)
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket {
            if (local != selected.local || localPort != 0) throw IOException("Unexpected source address")
            return open(host, port)
        }
    }
}
