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
import kotlinx.coroutines.withTimeoutOrNull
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
        const val PHONE_OWNER = "192.168.49.1"
        const val DESKTOP_STATION = "192.168.49.250"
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
    private var candidateOwner = ""
    private var peerKey = ""
    private var nextTry = 0L
    private var nextDiscovery = 0L
    private var negotiating = false
    // Both endpoints can initiate a normal WPS negotiation. Some peers ignore an
    // incoming GO request in the passive authorization state, so try both modes.
    private var attempt = 0
    private var authorizedUntil = 0L
    private var inviteUntil = 0L
    private var waitingOnly=false
    private var lastRecoveryState=""
    var ownerAcknowledgment:ByteArray?=null;private set
    private var nextOwnerJoin=0L
    private var provisionedUntil=0L
    private var nextHostAttempt=0L
    private var hostLastUsed=0L
    val joiningProvisioned get()=(negotiating && SystemClock.elapsedRealtime()<provisionedUntil) || (route?.owner==true && !app.link.authenticated)
    val authorizedDesktop get() = if(returningToDesktop) "pc/"+peerKey else if (registered && !fileGroup && peerKey.isNotEmpty() && (
        (route?.owner==true && !app.link.authenticated) || (route==null && ((negotiating && SystemClock.elapsedRealtime()<authorizedUntil) ||
        SystemClock.elapsedRealtime()<inviteUntil)))) "pc/"+peerKey else null
    private var returnPeer=""
    private var returnUntil=0L
    private var returnJoining=false
    val returningToDesktop get() = registered && !fileGroup && peerKey.isNotEmpty() && returnPeer==peerKey && SystemClock.elapsedRealtime()<returnUntil
    private fun clearReturn() { returnPeer="";returnUntil=0;returnJoining=false;ownerAcknowledgment=null }
    private var nextInvitedGroup=0L
    fun tryInvitedGroup(){nextInvitedGroup=0;nextTry=0}
    private fun sharedGroup()=(app.link.pendingGroup() ?: app.prefs.value.peers.find{it.id==peerKey})?.takeIf{it.id==peerKey && it.groupName.isNotEmpty()}
    private fun joinExisting(c:WifiP2pManager.Channel, peer:Peer):Boolean {
        val now=SystemClock.elapsedRealtime()
        if(now<nextInvitedGroup || negotiating)return false
        nextInvitedGroup=now+60_000
        nextTry=now+22_000
        val config=WifiP2pConfig.Builder().setNetworkName(peer.groupName)
            .setPassphrase(peer.groupPassphrase).enablePersistentMode(false).build()
        negotiating=true
        manager.connect(c,config,object:WifiP2pManager.ActionListener{
            override fun onSuccess(){message.value="Joining the desktop’s active Wi-Fi Direct group";schedule(500)}
            override fun onFailure(reason:Int){negotiating=false;nextTry=0;schedule(1000)}
        })
        return true
    }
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
        clearReturn()
        revision++
        main.removeCallbacks(refresh)
        if (registered) app.unregisterReceiver(receiver)
        registered = false
        channel?.close()
        channel = null
        peerKey = ""; target = ""; nextTry = 0; nextDiscovery = 0; negotiating = false; authorizedUntil=0; inviteUntil=0; provisionedUntil=0; attempt=0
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
        if(returningToDesktop)android.util.Log.i("PhoneBridgeReturn","Desktop authenticated after radio handoff")
        clearReturn()
        if (candidateOwner.isNotEmpty()) target = candidateOwner
        if (target.isNotEmpty()) choices.edit().putString(id, target).apply()
        peerKey = id
    }

    fun requestSavedDesktop(id: String) {
        tryInvitedGroup(); start(id)
        if(sharedGroup()!=null){schedule(100);return}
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

    private fun groupName(key:ByteArray,phone:Boolean):String {
        val path=if(phone)"desktop/phone-group/" else "desktop/group/"
        val slug=ShareKeys.mac(key,path+"ssid").hexShare().take(14).uppercase()
        return "DIRECT-"+slug.take(2)+(if(phone)"-PBPH" else "-PBPC")+slug.drop(2)
    }
    private fun savedGroupName(phone: Boolean = true):String?=app.prefs.value.peers.find{it.id==peerKey}?.let{p->
        runCatching{ShareKeys.raw(p.discoveryKey).takeIf{it.size==32}?.let{groupName(it,phone)}}.getOrNull()
    }
    private fun groupConfig(key:ByteArray,frequency:Int,phone:Boolean=false):WifiP2pConfig {
        val path=if(phone)"desktop/phone-group/" else "desktop/group/"
        // BSSID and P2P device addresses may differ. The unique SSID and key
        // select the intended group. inspect() still checks its owner and subnet.
        return WifiP2pConfig.Builder().setNetworkName(groupName(key,phone))
            .setPassphrase(b64(ShareKeys.mac(key,path+"psk"))).enablePersistentMode(false)
            .apply{if(frequency>0)setGroupOperatingFrequency(frequency)}.build()
    }

    private fun canHost(peer:String)=registered && peer=="pc/"+peerKey && peer==app.prefs.value.peer?.discoveryId &&
        app.prefs.value.enabled && app.sharing.desktopBeaconAllowed && !fileGroup && !app.sharing.fileRadioInUse &&
        (route==null || route?.owner==true) && !app.personalCallInProgress

    /** Ordinary paired PC beacons also wake a handset that has already accepted the phone-owner role. */
    internal fun savedDesktopSeen(peer:String){
        if(returningToDesktop || !canHost(peer) || route!=null || choices.getLong("host/"+peerKey,0L)<=0L)return
        val frequency=choices.getInt("hostChannel/"+peerKey,0)
        hostForDesktop(peer,frequency)
    }

    private fun hostForDesktop(peer:String,frequency:Int){
        fun allowed()=canHost(peer)
        if(!allowed())return
        val c=currentChannel() ?: return
        val saved=app.prefs.value.peers.find{it.discoveryId==peer} ?: return
        val key=runCatching{ShareKeys.raw(saved.discoveryKey)}.getOrNull()?.takeIf{it.size==32} ?: return
        val now=SystemClock.elapsedRealtime()
        if(route?.owner==true){
            hostLastUsed=now
            if(!app.link.authenticated && now>=nextHostAttempt){nextHostAttempt=now+3500;app.link.start(peerKey)}
            return
        }
        if(now<nextHostAttempt)return
        nextHostAttempt=now+3500
        manager.requestGroupInfo(c){group->
            if(channel!==c || !allowed() || group!=null)return@requestGroupInfo
            fun host(){
                if(channel!==c || !allowed())return
                waitingOnly=true;negotiating=true;authorizedUntil=now+50_000;provisionedUntil=authorizedUntil;nextTry=authorizedUntil
                manager.createGroup(c,groupConfig(key,frequency,true),object:WifiP2pManager.ActionListener{
                    override fun onSuccess(){hostLastUsed=SystemClock.elapsedRealtime();nextHostAttempt=hostLastUsed+10_000;schedule(250);android.util.Log.i("PhoneBridgeP2p","Hosting the saved desktop group")}
                    override fun onFailure(reason:Int){android.util.Log.i("PhoneBridgeP2p","Phone-owned group request result $reason")}
                })
            }
            if(negotiating && !waitingOnly)manager.cancelConnect(c,object:WifiP2pManager.ActionListener{
                override fun onSuccess()=host()
                override fun onFailure(reason:Int)=host()
            }) else host()
        }
    }

    internal fun ownerReady(peer:String,window:BluetoothPresence.OwnerWindow,announcement:ByteArray) {
        if(window.returning) {
            if(peer!="pc/"+peerKey || target.isEmpty() || returnJoining || route!=null || app.personalCallInProgress ||
                fileGroup || app.sharing.fileRadioInUse || (!returningToDesktop && peer!=authorizedDesktop))return
            val c=currentChannel() ?:return
            val key=app.prefs.value.peer?.takeIf{it.id==peerKey}?.discoveryKey?.let(ShareKeys::raw) ?:return
            val ack=BluetoothPresence.ownerAck(key,announcement)
            if(ownerAcknowledgment?.contentEquals(ack)==true)return
            val wait=window.slot*BluetoothPresence.READY_SLOT_MS-System.currentTimeMillis()
            if(wait !in 1000L..28_000L)return
            returnPeer=peerKey;returnUntil=SystemClock.elapsedRealtime()+90_000;nextTry=returnUntil
            ownerAcknowledgment=ack
            app.sharing.refresh()
            // Linux arms its P2P profile before its credentialed group starts. Stop listening
            // for generic WPS invitations once the selected desktop has reserved the channel.
            manager.stopPeerDiscovery(c,listener("Waiting for the enrolled desktop group"){})
            android.util.Log.i("PhoneBridgeP2p","Scheduled the saved desktop rendezvous")
            main.postDelayed({
                if(!returningToDesktop || channel!==c || route!=null || returnJoining ||
                    ownerAcknowledgment?.contentEquals(ack)!=true || app.personalCallInProgress)return@postDelayed
                returnJoining=true
                fun join() {
                    if(!returningToDesktop || channel!==c || route!=null)return
                    android.util.Log.i("PhoneBridgeReturn","Requesting saved desktop group")
                    manager.connect(c,groupConfig(key,window.frequency),object:WifiP2pManager.ActionListener {
                        override fun onSuccess(){android.util.Log.i("PhoneBridgeP2p","Android accepted the enrolled group")}
                        override fun onFailure(reason:Int){
                            android.util.Log.i("PhoneBridgeReturn","Return request failed: $reason")
                            clearReturn();schedule(1000)
                        }
                    })
                }
                // A queued WPS provision-discovery request otherwise leaves Samsung in its user-authorization state.
                manager.cancelConnect(c,object:WifiP2pManager.ActionListener {
                    override fun onSuccess(){main.postDelayed(::join,200)}
                    override fun onFailure(reason:Int){join()}
                })
                main.postDelayed({
                    if(returnJoining && route==null && ownerAcknowledgment?.contentEquals(ack)==true) {
                        android.util.Log.i("PhoneBridgeReturn","Saved desktop group did not form")
                        clearReturn();nextTry=0;schedule(250)
                    }
                },22_000)
            },wait+850)
            return
        }
        if(returningToDesktop)return
        if(window.phoneHosts){
            if(!canHost(peer))return
            if(choices.getLong("host/"+peerKey,0L)==0L || choices.getInt("hostChannel/"+peerKey,-1)!=window.frequency)
                choices.edit().putLong("host/"+peerKey,1L).putInt("hostChannel/"+peerKey,window.frequency).apply()
            hostForDesktop(peer,window.frequency);return
        }
        // A replacement PC adapter may need the GO role. Yield only our own idle
        // saved group in response to the paired desktop's authenticated advertisement.
        if (!window.live && canHost(peer) && route?.owner == true && !app.link.authenticated) {
            val c = currentChannel() ?: return
            manager.requestGroupInfo(c) { group ->
                if (channel !== c || !canHost(peer) || app.link.authenticated || group?.isGroupOwner != true ||
                    group.networkName != savedGroupName() || group.clientList.isNotEmpty()) return@requestGroupInfo
                choices.edit().remove("host/"+peerKey).apply()
                manager.removeGroup(c, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        if (channel !== c) return
                        publish(null, 0)
                        negotiating = true; waitingOnly = true
                        nextTry = SystemClock.elapsedRealtime() + 45000
                        provisionedUntil = nextTry; authorizedUntil = nextTry
                        manager.discoverPeers(c, listener("Finding the paired desktop group") { readPeers() })
                        ownerReady(peer, window, announcement)
                    }
                    override fun onFailure(reason: Int) { schedule(600) }
                })
            }
            return
        }
        fun allowed()=peer==authorizedDesktop && joiningProvisioned && !fileGroup &&
            !app.sharing.fileRadioInUse && !app.personalCallInProgress
        if(!allowed())return
        val c=currentChannel() ?: return
        val saved=app.prefs.value.peers.find{it.discoveryId==peer} ?: return
        val key=runCatching{ShareKeys.raw(saved.discoveryKey)}.getOrNull()?.takeIf{it.size==32} ?: return
        fun join() {
            val now=SystemClock.elapsedRealtime()
            if(channel!==c || !allowed() || now<nextOwnerJoin)return
            nextOwnerJoin=now+1500
            manager.requestGroupInfo(c){ group->
                if(group!=null || channel!==c || !allowed())return@requestGroupInfo
                waitingOnly=false
                manager.connect(c,groupConfig(key,window.frequency),object:WifiP2pManager.ActionListener{
                    override fun onSuccess(){
                        nextOwnerJoin=SystemClock.elapsedRealtime()+12_000
                        android.util.Log.i("PhoneBridgeP2p","Joining advertised desktop group at ${window.frequency} MHz")
                    }
                    override fun onFailure(reason:Int){android.util.Log.i("PhoneBridgeP2p","Advertised group join result $reason")}
                })
            }
        }
        if(window.live){join();return}
        val ack=BluetoothPresence.ownerAck(key,announcement)
        if(ownerAcknowledgment?.contentEquals(ack)==true)return
        choices.edit().putLong("fast/"+peerKey,System.currentTimeMillis()).remove("host/"+peerKey).apply()
        ownerAcknowledgment=ack;app.sharing.refresh()
        val wait=window.slot*BluetoothPresence.READY_SLOT_MS+2600-System.currentTimeMillis()
        // A live announcement can start the join sooner. The clocked attempt also
        // works when Bluetooth scanning misses the short-lived group-start packet.
        main.postDelayed({if(ownerAcknowledgment?.contentEquals(ack)==true)join()},wait.coerceIn(0,24_000))
    }

    private fun negotiate() {
        val c = currentChannel() ?: return
        val now = SystemClock.elapsedRealtime()
        if (negotiating) {
            if (now < nextTry) return
            // Only expire our own outstanding request, after inspect confirmed there is no group.
            negotiating = false
            nextTry = now + 1200
            if(waitingOnly){waitingOnly=false;schedule(1300);return}
            manager.cancelConnect(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { schedule(1300) }
                override fun onFailure(reason: Int) { schedule(1300) }
            })
            return
        }
        val saved = app.prefs.value.peers.firstOrNull { it.id == peerKey }
        authorizedUntil=0
        val key = saved?.let { runCatching { ShareKeys.raw(it.discoveryKey) }.getOrNull() }?.takeIf { it.size == 32 }
        waitingOnly=false
        val mode=attempt
        attempt=(attempt+1)%3
        val seenOwner=System.currentTimeMillis()-choices.getLong("fast/"+peerKey,0L) in 0L..1_800_000L
        val provisioned = key!=null && (mode==0 || (seenOwner && app.sharing.desktopBeaconAllowed))
        val passive = mode==1 && Build.VERSION.SDK_INT>=36
        nextTry = now + if (provisioned) 45_000 else 35_000
        provisionedUntil=if(provisioned) nextTry-3000 else 0
        negotiating = true
        if(provisioned && app.sharing.bluetoothPermitted && app.prefs.value.bluetoothDiscovery!=BluetoothDiscovery.OFF){
            // Stay discoverable while NM looks up its saved peer. Start the fast join
            // only once the owner reports its group and channel over authenticated BLE.
            waitingOnly=true;nextOwnerJoin=0;ownerAcknowledgment=null;authorizedUntil=provisionedUntil
            manager.discoverPeers(c,listener("Waiting for the paired desktop group"){readPeers()});app.sharing.refresh()
            android.util.Log.i("PhoneBridgeP2p","Waiting for saved desktop owner announcement")
            return
        }
        @Suppress("DEPRECATION")
        val base = if (provisioned) groupConfig(requireNotNull(key),0) else if (passive && Build.VERSION.SDK_INT>=36) WifiP2pConfig.Builder()
            .setDeviceAddress(MacAddress.fromString(target)).setAuthorizeConnectionFromPeerEnabled(true).enablePersistentMode(false).build()
            else WifiP2pConfig.Builder().setDeviceAddress(MacAddress.fromString(target)).enablePersistentMode(false).build()
        val config = if(provisioned)base else base.apply {
            deviceAddress = target
            groupOwnerIntent = 0
            wps.setup = WpsInfo.PBC
        }
        manager.connect(c, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (saved!=null && peerKey==saved.id && channel===c) {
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

    /** Release only the secondary station association created from this desktop's invitation. */
    suspend fun leaveJoinedGroup(peer:Peer):Boolean {
        if(peer.groupName.isEmpty() || !permitted() || manager==null || fileGroup)return false
        val c=manager.initialize(app,Looper.getMainLooper(),null)
        return try {
            withTimeoutOrNull(7500){
                val current=group(c) ?:return@withTimeoutOrNull true
                if(current.isGroupOwner || current.networkName!=peer.groupName)return@withTimeoutOrNull false
                val owner=suspendCancellableCoroutine<String?> { wait->
                    manager.requestConnectionInfo(c){if(wait.isActive)wait.resume(it?.groupOwnerAddress?.hostAddress)}
                }
                if(owner!=HOST)return@withTimeoutOrNull false
                val removed=suspendCancellableCoroutine<Boolean> { wait->
                    manager.removeGroup(c,object:WifiP2pManager.ActionListener{
                        override fun onSuccess(){if(wait.isActive)wait.resume(true)}
                        override fun onFailure(reason:Int){if(wait.isActive)wait.resume(false)}
                    })
                }
                if(removed)while(group(c)?.networkName==peer.groupName)delay(150)
                removed
            }==true
        } finally {c.close()}
    }

    /** Give a sender-hosted file transfer exclusive use of the shared P2P radio. */
    suspend fun yieldToFiles() {
        val desktop=app.prefs.value.peer
        val resume=Build.VERSION.SDK_INT>=36 && route?.owner==false && app.link.authenticated && desktop?.id==peerKey && desktop?.discoveryKey.orEmpty().isNotEmpty() &&
            app.sharing.bluetoothPermitted && app.prefs.value.bluetoothDiscovery!=BluetoothDiscovery.OFF &&
            app.link.confirmed(Frame("device.radio.depart"),1800)
        clearReturn()
        if(resume){returnPeer=peerKey;android.util.Log.i("PhoneBridgeReturn","Desktop reserved for radio handoff")}
        fileGroup = true
        revision++
        val c = currentChannel() ?: return
        val current = group(c)
        val ourGroup = current != null && (if(current.isGroupOwner)current.networkName==savedGroupName()
            else target.isNotBlank() && target.equals(current.owner?.deviceAddress, true))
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
            withTimeout(7000) { while (group(c)?.networkName==current?.networkName && current!=null) delay(150) }
            publish(null, 0)
        }
    }

    fun filesFinished() {
        fileGroup = false
        authorizedUntil=0;inviteUntil=0
        attempt=0
        nextTry = 0
        nextDiscovery = 0
        negotiating=false;waitingOnly=false
        if(registered && returnPeer==peerKey && peerKey.isNotEmpty()) {
            returnUntil=SystemClock.elapsedRealtime()+90_000
            inviteUntil=returnUntil;nextTry=returnUntil
            currentChannel()?.let { manager.discoverPeers(it,listener("Reconnecting to the saved desktop"){readPeers()}) }
            android.util.Log.i("PhoneBridgeReturn","Ready after peer group release")
            app.sharing.refresh()
        }
        if (registered) schedule(200)
    }

    private fun inspect() {
        schedule(4000)
        if (fileGroup) return
        val c = currentChannel() ?: run { publish(null, 0); return }
        val stamp = ++revision
        manager.requestGroupInfo(c) { group ->
            if (channel !== c || stamp != revision) return@requestGroupInfo
            val state="group="+(group!=null)+" target="+target.isNotEmpty()+" reserved="+app.sharing.fileRadioInUse+" waiting="+negotiating
            if(state!=lastRecoveryState){lastRecoveryState=state;android.util.Log.i("PhoneBridgeP2p","Desktop recovery "+state)}
            if(group!=null && group.isGroupOwner && group.networkName==savedGroupName()){
                val now=SystemClock.elapsedRealtime()
                if(app.link.authenticated || app.sharing.ui.value.busy || app.personalCallInProgress || hostLastUsed==0L)hostLastUsed=now
                if(now-hostLastUsed>90_000){
                    hostLastUsed=now;manager.removeGroup(c,listener("Waiting for the saved desktop"){schedule(400)});publish(null,0);return@requestGroupInfo
                }
                manager.requestConnectionInfo(c){info->
                    if(channel!==c || stamp!=revision)return@requestConnectionInfo
                    val local=(info?.groupOwnerAddress as? Inet4Address)?.takeIf{it.hostAddress==PHONE_OWNER}
                    val iface=group.`interface`
                    val owns=local!=null && runCatching{NetworkInterface.getByName(iface)?.inetAddresses?.toList()?.contains(local)}.getOrDefault(false)==true
                    val link=if(info?.groupFormed==true && info.isGroupOwner && owns)
                        ShareRoute(true,iface,requireNotNull(local),InetAddress.getByName(DESKTOP_STATION),group.frequency) else null
                    publish(link,group.frequency)
                }
                return@requestGroupInfo
            }
            if (group == null || group.isGroupOwner ||
                (target.isNotEmpty() && !target.equals(group.owner?.deviceAddress, true) && group.networkName != savedGroupName(false) && group.networkName != sharedGroup()?.groupName)) {
                publish(null, 0)
                if(returningToDesktop)return@requestGroupInfo
                val shared=sharedGroup()
                if(group==null && shared!=null && !app.sharing.fileRadioInUse && !app.personalCallInProgress) {
                    if(negotiating && SystemClock.elapsedRealtime()>=nextTry && target.isEmpty())negotiating=false
                    if(joinExisting(c,shared))return@requestGroupInfo
                }
                if (group == null && target.isNotEmpty() &&
                    SystemClock.elapsedRealtime() >= nextTry && !app.sharing.fileRadioInUse) {
                    val visible=peers.value.any{it.deviceAddress.equals(target,true)}
                    val canAnnounce=app.sharing.desktopBeaconAllowed && app.prefs.value.peers.any{it.id==peerKey && it.discoveryKey.isNotEmpty()}
                    // A returning desktop may hear BLE before a P2P scan reports it. Only announce
                    // willingness to join our saved group in that window. Never send blind WPS.
                    if(!visible && !negotiating && canAnnounce)attempt=0
                    if (negotiating || visible || canAnnounce) negotiate()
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
                    host?.hostAddress == HOST && local != null) ShareRoute(false, iface, local, host, group.frequency) else null
                candidateOwner = if (link != null && (group.networkName == savedGroupName(false) || group.networkName == sharedGroup()?.groupName)) group.owner?.deviceAddress.orEmpty() else ""
                publish(link, group.frequency)
            }
        }
    }

    private fun publish(selected: ShareRoute?, mhz: Int) {
        if (selected == null || selected.owner) candidateOwner = ""
        val switched = route != selected
        if (!switched && frequency == mhz) return
        route = selected; frequency = mhz
        if (selected != null) { negotiating = false; inviteUntil=0; provisionedUntil=0;attempt=0;nextTry=0; message.value = "Connected over Wi-Fi Direct" }
        changed(switched)
    }

    /** Android also supports local-only P2P groups without a ConnectivityManager Network. */
    fun sockets(selected: ShareRoute, opened: (Socket) -> Unit = {}): SocketFactory = boundSockets(selected, opened) { route == selected }

    /** USB tethering is a downstream interface and may not have a ConnectivityManager Network. */
    @Suppress("DEPRECATION")
    fun wiredRoute(host: InetAddress): ShareRoute? {
        val ethernet = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true }
            .mapNotNull { cm.getLinkProperties(it)?.interfaceName }.toSet()
        for (iface in NetworkInterface.getNetworkInterfaces().toList()) {
            if (iface.name !in ethernet && !Regex("(rndis|usb|ncm)[0-9]+").matches(iface.name)) continue
            for (addr in iface.interfaceAddresses) {
                val bits = addr.networkPrefixLength.toInt()
                if (bits <= 0 || addr.address.address.size != host.address.size || addr.address == host) continue
                if (android.net.IpPrefix(addr.address, bits).contains(host))
                    return ShareRoute(false, iface.name, addr.address, host)
            }
        }
        return null
    }
    @Suppress("DEPRECATION")
    fun meteredInterface(iface:String):Boolean = cm.allNetworks.any { network->
        cm.getLinkProperties(network)?.interfaceName==iface &&
            cm.getNetworkCapabilities(network)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)==false
    }
    fun wiredSockets(selected: ShareRoute): SocketFactory = boundSockets(selected) { wiredRoute(selected.host) == selected }

    private fun boundSockets(selected: ShareRoute, opened: (Socket) -> Unit = {}, current: () -> Boolean): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket {
            if (!current()) throw IOException("The selected connection changed")
            val socket = Socket()
            try {
                @Suppress("DEPRECATION")
                cm.allNetworks.firstOrNull { cm.getLinkProperties(it)?.interfaceName == selected.iface }?.bindSocket(socket)
                socket.bind(InetSocketAddress(selected.local, 0))
                opened(socket)
                return socket
            } catch (e: Exception) { socket.close(); throw e }
        }
        private fun open(address: InetAddress, port: Int): Socket {
            if (address != selected.host) throw IOException("Destination is outside the selected connection")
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
