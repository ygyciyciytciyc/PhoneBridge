package dev.localworkbench.phonebridge

import android.Manifest
import android.app.*
import android.content.*
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.File
import java.util.UUID

data class ShareView(val files:List<FileMeta> = emptyList(),val status:String="",val busy:Boolean=false,
    val preparing:Boolean=false,val retryNfc:Boolean=false,val bytes:Long=0,val method:String="",val role:String="",val sequence:Int=0,
    val connectingDesktop:Boolean=false)
class FileSharing(private val app: SharingApplication) {
    val ui=MutableStateFlow(ShareView())
    val transfers = TransferProgress(app)
    val prompt=MutableStateFlow<ShareContact?>(null)
    private val radio=ShareRadio(app)
    private val directory=ShareDirectory(app,this)
    private val bluetooth = ShareBluetooth(app)
    val bluetoothNearby = bluetooth.receivers.asStateFlow()
    val reachable = combine(directory.reachable, bluetoothNearby) { wifi, ble -> wifi + ble }
        .stateIn(app.scope, SharingStarted.Eagerly, emptySet())
    private var pairKeys: Map<String, ByteArray> = emptyMap()
    private var discoveryKeys: Map<String, ByteArray> = emptyMap()
    private var desktopWait: Job? = null
    private var offeringOverWifi = false
    private var backgroundRunning = false
    private var backgroundRequested = false
    private var sources=listOf<ShareSource>()
    private var staged:File?=null
    private var prepare:Job?=null
    private var job:Job?=null
    @Volatile private var interrupt:Closeable?=null
    private var foreground=false
    private var accepting=false
    private var reserving=false
    private var savedOfferPending=false
    private var personalRadio=false
    private var personalLooking=false
    val fileRadioInUse get() = personalRadio || (!ui.value.connectingDesktop && (reserving || savedOfferPending || ui.value.busy || ui.value.preparing || sources.isNotEmpty()))
    fun lookForPersonal(value:Boolean) { if(personalLooking!=value) { personalLooking=value; refresh() } }
    fun personalAvailable() = !fileRadioInUse && nearby() && !app.personalCallInProgress
    suspend fun offerPersonal(peer:ShareContact,g:ShareGrant,mode:PersonalMode):Boolean {
        if(!personalAvailable() || contacts().none { it.key==peer.key }) return false
        val salt=bluetooth.receiverSalt(peer.key)
        offeringOverWifi=true; refresh()
        return try { directory.offer(peer,g,salt,mode) } finally { offeringOverWifi=false; refresh() }
    }
    suspend fun <T> personalGroup(g:ShareGrant,owner:Boolean,use:suspend(ShareRoute)->T):T {
        check(personalAvailable()) { "Wi-Fi Direct is busy. Finish the current transfer or call first." }
        personalRadio=true;directory.stop();bluetooth.configure(emptyMap(),false)
        try { app.link.wifi.yieldToFiles(); return use(radio.open(g,owner)) }
        finally { withContext(NonCancellable) { try { radio.close(g) } finally { personalRadio=false; app.link.wifi.filesFinished();refresh() } } }
    }
    private val seen=mutableMapOf<String,Long>()
    private val folder=File(app.cacheDir,"share-outgoing")
    private val disk=Mutex()
    private var servingOnCallLink=false
    private var desktopDownload:ShareDownloads?=null
    private var desktopId=""
    private var desktopLast=0L
    private var desktopPeer=""
    private var verifyingDesktop=false
    private var transferGuard:Job?=null
    init {
        folder.mkdirs()
        folder.listFiles()?.forEach { it.deleteRecursively() }
        app.scope.launch {
            app.prefs.map { p -> p.shareContacts.map { it.key }.toSet() to
                p.peers.filter { it.discoveryKey.isNotEmpty() }.associate { it.discoveryId to it.discoveryKey } }
                .distinctUntilChanged().collectLatest { (wanted, desktops) ->
                val retained = pairKeys.filterKeys { it in wanted }
                val pcKeys = desktops.mapNotNull { (id, value) ->
                    runCatching { ShareKeys.raw(value) }.getOrNull()?.takeIf { it.size == 32 }?.let { id to it }
                }.toMap()
                pairKeys = retained
                discoveryKeys = retained + pcKeys
                refresh()
                pairKeys = withContext(Dispatchers.IO) {
                    retained + (wanted - retained.keys).mapNotNull { id ->
                        runCatching { id to ShareKeys.pair(id) }.getOrNull()
                    }.toMap()
                }
                discoveryKeys = pairKeys + pcKeys
                refresh()
            }
        }
        app.scope.launch { app.prefs.collect { refresh() } }
        app.scope.launch {
            combine(bluetooth.looking, bluetooth.receivers) { senders, receivers -> senders to receivers }
                .collect { refresh() }
        }
    }
    val nearbyDiscovery get() = directory.browsing
    fun me()=ShareContact(ShareKeys.publicKey,app.prefs.value.shareName)
    fun contacts() = app.prefs.value.shareContacts
    fun nearby()=app.hasPermission(Manifest.permission.NEARBY_WIFI_DEVICES) && app.localNetworkAllowed
    fun readyToSend()=ui.value.files.isNotEmpty() && !ui.value.busy && !ui.value.preparing && !reserving
    fun canTapReceive()=!personalRadio && foreground && accepting && nearby() && app.prefs.value.shareName.isNotBlank() &&
        !ui.value.busy && !reserving && !ui.value.preparing && sources.isEmpty()
    fun setVisible(visible:Boolean,receive:Boolean) {
        if(foreground!=visible || accepting!=receive)android.util.Log.i("PhoneBridgeFiles","Sharing foreground=$visible receiving=$receive")
        foreground=visible;accepting=receive;refresh()
    }
    val bluetoothPermitted get() = bluetooth.permitted
    fun discoveryService(running: Boolean) {
        backgroundRunning = running
        backgroundRequested = running
        refresh()
    }
    private fun bluetoothReceiveWindow() = if (foreground) accepting else
        backgroundRunning && app.prefs.value.bluetoothDiscovery == BluetoothDiscovery.BACKGROUND

    fun refresh() {
        val p = app.prefs.value
        val background = ShareDiscoveryService.eligible(app, p)
        if (!background && backgroundRequested) {
            backgroundRequested = false
            app.stopService(Intent(app, ShareDiscoveryService::class.java))
        } else if (background && foreground && !backgroundRequested) {
            backgroundRequested = ShareDiscoveryService.start(app)
        }
        if (savedOfferPending) {
            if (p.bluetoothDiscovery == BluetoothDiscovery.OFF) bluetooth.configure(emptyMap(), false)
            return
        }
        if(personalRadio) return
        val ready = nearby() && p.shareName.isNotBlank() && !ui.value.busy
        val enabled = ready && p.bluetoothDiscovery != BluetoothDiscovery.OFF && app.ownsShareDiscovery &&
            (foreground || (background && backgroundRunning))
        val looking = foreground && (sources.isNotEmpty() || personalLooking) && !ui.value.preparing && !ui.value.connectingDesktop
        bluetooth.configure(if (enabled) discoveryKeys else emptyMap(),
            enabled && (looking || (bluetoothReceiveWindow() && sources.isEmpty() && !ui.value.preparing)), looking)
        val legacy = foreground && (!enabled || !bluetooth.permitted)
        val wifiOffer = enabled && (offeringOverWifi ||
            (bluetoothReceiveWindow() && bluetooth.looking.value.any { it in pairKeys }))
        // The Bluetooth scanner only reports presence. The existing Wi-Fi directory exchanges the signed offer.
        directory.configure(if (ready && (legacy || wifiOffer)) pairKeys else emptyMap(), legacy)
    }
    fun name(value:String) { val n=value.trim();if(n.isNotBlank() && n.toByteArray().size<=48)app.set { it.copy(shareName=n) } }
    fun saveChoice(choice: ContactSaveChoice) {
        val peer = prompt.value ?: return
        if (choice != ContactSaveChoice.ONCE) app.set { it.withShareChoice(choice, peer) }
        prompt.value = null
    }
    fun forget(key:String) { app.set { it.copy(shareContacts=it.shareContacts.filterNot { c->c.key==key }) };refresh() }
    fun rememberPersonal(peer:ShareContact) { offerSave(peer) }
    private fun offerSave(peer:ShareContact) {
        val p=app.prefs.value
        if(!p.hideSavePrompt && digest(peer.key.toByteArray()) !in p.neverSave && contacts().none { it.key==peer.key }) prompt.value=peer
    }
    fun select(uris:List<Uri>,text:String?=null) {
        if(ui.value.busy || reserving || personalRadio)return
        prepare?.cancel()
        staged?.deleteRecursively();sources=emptyList()
        val path=File(folder,UUID.randomUUID().toString());staged=path
        ui.value=ShareView(preparing=true,status="Preparing files…",sequence=ui.value.sequence+1)
        prepare=app.scope.launch {
            try {
                sources=withContext(Dispatchers.IO) { stageShares(app,uris,text,path) }
                ui.update { it.copy(preparing=false,files=sources.map(ShareSource::meta),status="Ready to share") }
            } catch(e:CancellationException){throw e}
            catch(e:Exception){ui.update { it.copy(preparing=false,status="Could not read the selection. Choose the files again.") }}
        }
    }
    fun keepSelected(indices: Set<Int>) {
        if (!readyToSend() || indices.isEmpty() || indices.any { it !in sources.indices }) return
        sources = sources.filterIndexed { index, _ -> index in indices }
        ui.update { it.copy(files = sources.map(ShareSource::meta)) }
    }
    fun clear() { if(ui.value.busy || reserving)return;prepare?.cancel();staged?.deleteRecursively();staged=null;sources=emptyList()
        ui.value=ShareView(sequence=ui.value.sequence);refresh() }
    fun nfcRetry() { if(readyToSend())ui.update { it.copy(status="Ready to share · align the backs of both phones") } }
    private fun activityStart() { runCatching { app.startForegroundService(Intent(app,FileTransferService::class.java)) } }
    private fun activityStop() { app.stopService(Intent(app,FileTransferService::class.java)) }
    private fun progress(n:Long) { transfers.count(n); val before=ui.value.bytes;if(n-before>=128*1024 || n<before)ui.update { it.copy(bytes=n) } }
    fun retryNfc() { ui.update { it.copy(retryNfc=false,status="Ready to share") } }
    private suspend fun allowed(owner:Boolean,peer:String,id:String):Boolean {
        val p=app.settings.flow.first()
        if(!(if(owner)p.verifySending else p.verifyReceiving))return true
        val title=if(owner)"Verify outgoing transfer" else "Verify incoming transfer"
        ui.update {it.copy(status=title)}
        return app.transferApproval.verify(title,if(owner)"Send files to $peer" else "Receive files from $peer",
            (if(owner)"send" else "receive")+"/$id/$peer")
    }
    private fun declined(owner:Boolean,nfc:Boolean=false) {
        ui.update {it.copy(status=if(owner)"Verification incomplete. Files were not sent." else "Verification incomplete. No files were received.",
            retryNfc=owner && nfc)}
    }
    fun setVerification(sending:Boolean,enabled:Boolean) {
        if(ui.value.busy || reserving || app.transferApproval.pending.value!=null)return
        app.scope.launch {
            val label=if(sending)"outgoing" else "incoming"
            val action=if(enabled)"Enable" else "Disable"
            if(app.transferApproval.verify("Change file verification","$action verification for $label files","setting/$label/$enabled")){
                app.settings.edit { if(sending)it.copy(verifySending=enabled) else it.copy(verifyReceiving=enabled) }
            } else ui.update {it.copy(status="Verification settings were kept.")}
        }
    }
    private fun launchTransfer(peer:ShareContact?,g:ShareGrant,route:String,owner:Boolean,approved:Boolean=false,callLink:ShareRoute?=null) {
        val data=sources.toList()
        servingOnCallLink=callLink != null
        reserving=false
        ui.update { it.copy(busy=true,bytes=0,method=route,
            role=if(callLink?.owner ?: owner)"Wi-Fi host" else "Wi-Fi client",
            status=if(callLink != null)"Sending on the desktop call connection…" else if(owner)"Starting sender’s Wi-Fi group…" else "Joining sender’s Wi-Fi group…") }
        val peerName = peer?.name ?: app.link.desktop?.shareName?.ifBlank { app.link.ui.value.peer } ?: app.link.ui.value.peer
        transfers.begin(g.id, peerName, owner, if (owner) data.map { it.meta } else emptyList())
        directory.stop()
        bluetooth.configure(emptyMap(), false)
        job=app.scope.launch {
            var success=false
            try {
                if(!approved && !allowed(owner,peer?.name ?: app.link.ui.value.peer,g.id)){
                    declined(owner,route=="NFC")
                    return@launch
                }
                if(peer!=null && route=="NFC")offerSave(peer)
                activityStart()
                val link = if (callLink != null) {
                    check(app.link.authenticated && app.link.wifi.route == callLink) { "Desktop call connection changed" }
                    callLink
                } else {
                    val frequency = if (owner && route == "Paired PC") app.link.wifi.frequency else 0
                    app.link.wifi.yieldToFiles()
                    radio.open(g,owner,frequency)
                }
                android.util.Log.i("PhoneBridgeFiles","file link method=$route role="+(if(link.owner)"owner" else "client")+" interface="+link.iface+" local="+link.local.hostAddress+" host="+link.host.hostAddress)
                ui.update { it.copy(status=if(owner)"Sending files…" else "Receiving files…") }
                val files=if(owner) {
                    ShareStream.send(link,g,data,transfers::data,::progress){interrupt=it};data.map { it.meta }
                } else ShareStream.receive(app,link,g,transfers::data,::progress){interrupt=it}
                success=true
                ui.update { it.copy(bytes=files.sumOf { f->f.size },status=if(owner)"Sent "+count(files.size) else "Saved "+count(files.size)+" to Downloads/PhoneBridge") }
                android.util.Log.i("PhoneBridgeFiles","verified files="+files.size+" method=$route owner="+link.owner)
            } catch(e:CancellationException){ ui.update { it.copy(status=if(e is TimeoutCancellationException)"Sender’s Wi-Fi connection timed out. Try again." else "Transfer cancelled") } }
            catch(e:Exception) {
                android.util.Log.w("PhoneBridgeFiles","Transfer failed: "+e.javaClass.simpleName + if(e is javax.net.ssl.SSLException)" "+e.message?.take(220) else "")
                ui.update { it.copy(status="Transfer failed · "+(e.message?.takeIf { m->m.length<110 } ?: "Connection interrupted")) }
            } finally {
                runCatching { interrupt?.close() };interrupt=null
                transfers.finish(success, ui.value.status)
                servingOnCallLink=false
                if (callLink == null) try { radio.close(g) } finally { app.link.wifi.filesFinished() }
                if(owner && success){sources=emptyList();staged?.deleteRecursively();staged=null}
                ui.update { it.copy(busy=false,files=sources.map(ShareSource::meta)) };job=null;activityStop();refresh()
            }
        }
    }
    private fun count(n:Int)=if(n==1)"1 file" else "$n files"
    fun sendPhone(peer:ShareContact,g:ShareGrant,method:String) {
        if(!readyToSend())return
        launchTransfer(peer,g,method,true)
    }
    internal fun canReceiveSaved(viaBluetooth: Boolean): Boolean {
        if(personalRadio)return false
        if (!viaBluetooth) return canTapReceive()
        return bluetoothReceiveWindow() && bluetooth.permitted && app.prefs.value.bluetoothDiscovery != BluetoothDiscovery.OFF &&
            nearby() && app.prefs.value.shareName.isNotBlank() && !ui.value.busy && !ui.value.preparing &&
            !reserving && sources.isEmpty()
    }

    suspend fun receiveSaved(peer: ShareContact, grant: ShareGrant, viaBluetooth: Boolean, advertiseAck: suspend () -> Boolean) {
        if (!canReceiveSaved(viaBluetooth) || savedOfferPending) return
        savedOfferPending=true
        reserving=true
        activityStart()
        try {
            if (!advertiseAck()) return
            // A complete discovery cycle lets the sender see the acknowledgement.
            delay(13_000)
            if (contacts().none { it.key == peer.key } || !nearby()) return
            if (viaBluetooth && (!bluetoothReceiveWindow() || app.prefs.value.bluetoothDiscovery == BluetoothDiscovery.OFF)) return
            acceptTransfer(peer,grant,if (viaBluetooth) "Bluetooth discovery" else "Saved device")
        } finally {
            savedOfferPending=false
            reserving=false
            if (!ui.value.busy) activityStop()
            refresh()
        }
    }

    fun receivePhone(peer:ShareContact,g:ShareGrant,method:String):Boolean {
        if(!canTapReceive())return false
        return acceptTransfer(peer,g,method)
    }
    private fun acceptTransfer(peer:ShareContact,g:ShareGrant,method:String):Boolean {
        seen.entries.removeAll { SystemClock.elapsedRealtime()-it.value>180_000 }
        if(seen.putIfAbsent(g.id,SystemClock.elapsedRealtime())!=null)return false
        launchTransfer(peer,g,method,false);return true
    }
    fun sendSaved(peer:ShareContact) {
        if(!readyToSend())return
        reserving=true;ui.update { it.copy(status="Contacting "+peer.name+"…") }
        app.scope.launch {
            val g=runCatching { ShareKeys.grant(ShareKeys.pair(peer.key)) }.getOrNull()
            if(g!=null && !allowed(true,peer.name,g.id)){reserving=false;declined(true);return@launch}
            val discoverySalt = bluetooth.receiverSalt(peer.key)
            if (discoverySalt != null) {
                offeringOverWifi = true
                refresh()
            }
            val accepted = try {
                g != null && contacts().any { it.key == peer.key } && runCatching {
                    directory.offer(peer, g, discoverySalt)
                }.getOrDefault(false)
            } finally { offeringOverWifi = false }
            if(accepted && g!=null) launchTransfer(peer,g,if(discoverySalt!=null)"Bluetooth discovery" else "Saved device",true,approved=true)
            else {reserving=false;ui.update { it.copy(status="Device is no longer reachable") };refresh()}
        }
    }
    fun sendToDesktop(peer: Peer) {
        if (app.link.authenticated && app.link.peerId == peer.id) { sendDesktop(); return }
        if (!readyToSend() || peer.discoveryId !in bluetoothNearby.value || !isSavedDesktop(peer)) return
        if (app.link.authenticated) {
            ui.update { it.copy(status="Disconnect the current desktop to send to " + peer.name) }
            return
        }
        reserving=true
        ui.update { it.copy(connectingDesktop=true, status="Connecting to " + peer.name + " over Wi-Fi Direct…") }
        refresh()
        desktopWait=app.scope.launch {
            val connected = try {
                app.settings.edit { prefs ->
                    if (prefs.peers.any { it.id == peer.id && it.pin == peer.pin }) prefs.copy(active=peer.id,enabled=true) else prefs
                }
                if (!isSavedDesktop(peer)) false else {
                    app.link.start(peer.id)
                    app.recover()
                    // The radio can spend more than one negotiation cycle returning from a phone-hosted group.
                    withTimeoutOrNull(240_000) {
                        app.link.ui.first { it.authenticated && app.link.peerId == peer.id }; true
                    } == true
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false }
            finally {
                reserving=false
                ui.update { it.copy(connectingDesktop=false) }
                desktopWait=null
                refresh()
            }
            if (connected && app.link.peerId == peer.id) sendDesktop()
            else ui.update { it.copy(status=peer.name + " could not connect over Wi-Fi Direct. Tap to retry.") }
        }
    }
    fun cancelDesktopWait() {
        desktopWait?.cancel()
        ui.update { it.copy(status="Ready to share") }
    }
    private fun isSavedDesktop(peer: Peer) = app.prefs.value.peers.any { it.id == peer.id && it.pin == peer.pin }

    fun sendDesktop() {
        if(!readyToSend() || !app.link.authenticated)return
        reserving=true;ui.update { it.copy(status="Offering the files over Wi-Fi Direct…") }
        app.scope.launch {
            val g=ShareKeys.grant(ShareKeys.randomBytes(32))
            val id=app.link.peerId
            val name=app.link.desktop?.shareName?.ifBlank {app.link.ui.value.peer} ?:app.link.ui.value.peer
            if(!allowed(true,name,g.id)){reserving=false;declined(true);return@launch}
            if(!app.link.authenticated || app.link.peerId!=id){reserving=false;ui.update {it.copy(status="Desktop disconnected")};return@launch}
            val prefs=app.prefs.value
            val callLink=app.link.wifi.route?.takeIf { prefs.desktopMode && prefs.calls }
            val operation=if (callLink != null) "share.connectedOffer" else "share.p2pOffer"
            val grant=JsonObject(wire.encodeToJsonElement(g).jsonObject + ("frequency" to JsonPrimitive(app.link.wifi.frequency)))
            val ok=app.link.confirmed(Frame(operation,obj("grant" to grant,"name" to prefs.shareName)),5000)
            if(ok && app.link.authenticated && app.link.peerId==id && (callLink == null || app.link.wifi.route == callLink))
                launchTransfer(null,g,"Paired PC",true,approved=true,callLink=callLink)
            else {reserving=false;ui.update { it.copy(status="The desktop could not accept this transfer") }}
        }
    }
    fun cancel() { job?.cancel();runCatching { interrupt?.close() };if(desktopId.isNotBlank())desktopLost() }
    fun desktopLost(){
        if(servingOnCallLink) { job?.cancel(); runCatching { interrupt?.close() } }
        if(verifyingDesktop)app.transferApproval.cancel()
        if(desktopId.isBlank())return
        app.scope.launch { disk.withLock { if(desktopId.isNotBlank()) closeDesktop("Desktop transfer interrupted") } }
    }
    private fun closeDesktop(message:String, success:Boolean=false) {
        transfers.finish(success, message)
        desktopDownload?.close();desktopDownload=null;desktopId="";desktopPeer=""
        transferGuard?.cancel();transferGuard=null;ui.update { it.copy(busy=false,status=message) }
        activityStop();refresh()
    }
    suspend fun desktopPacket(type:String,p:JsonObject,peer:String,generation:Int):Boolean=disk.withLock {
        try {
            val id=p.s("id");require(UUID.fromString(id).toString()==id)
            if(type=="share.begin"){
                if(ui.value.busy || reserving || app.prefs.value.shareName.isBlank())return@withLock false
                val files=wire.decodeFromJsonElement<List<FileMeta>>(p.getValue("files"))
                checkManifest(files)
                reserving=true;verifyingDesktop=true
                try {
                    if(!allowed(false,app.link.ui.value.peer,id)){declined(false);return@withLock false}
                    if(!app.link.current(peer,generation))return@withLock false
                } finally {reserving=false;verifyingDesktop=false}
                desktopDownload=ShareDownloads(app,files);desktopId=id;desktopPeer=peer
                ui.update { it.copy(busy=true,status="Receiving from "+app.link.ui.value.peer+"…",bytes=0,method="Paired PC",role="Wi-Fi client") }
                transfers.begin(id, app.link.desktop?.shareName?.ifBlank { app.link.ui.value.peer } ?: app.link.ui.value.peer, false, files)
                transfers.data(files)
                directory.stop();bluetooth.configure(emptyMap(),false);activityStart()
                transferGuard=app.scope.launch { while(desktopId==id){ delay(5000);if(SystemClock.elapsedRealtime()-desktopLast>30_000){desktopLost();break} } }
            } else {
                val dest=desktopDownload ?:return@withLock false
                if(id!=desktopId || peer!=desktopPeer)return@withLock false
                when(type){
                    "share.chunk"->{
                        require(p.l("index")==dest.index.toLong() && p.l("offset")==dest.offset)
                        val encoded=p.s("data");require(encoded.length in 1..300_000)
                        val chunk=android.util.Base64.decode(encoded,android.util.Base64.NO_WRAP)
                        withContext(Dispatchers.IO){dest.write(chunk)};ui.update { it.copy(bytes=it.bytes+chunk.size) }; transfers.count(ui.value.bytes)
                    }
                    "share.endFile"->{require(p.l("index")==dest.index.toLong());withContext(Dispatchers.IO){dest.finish(p.s("hash"))}}
                    "share.commit"->{withContext(Dispatchers.IO){dest.commit()};closeDesktop("Saved "+count(dest.files.size)+" to Downloads/PhoneBridge",true)}
                    "share.abort"->closeDesktop("Desktop transfer cancelled")
                    else->return@withLock false
                }
            }
            desktopLast=SystemClock.elapsedRealtime();true
        } catch(e:Exception){ if(desktopId.isNotBlank())closeDesktop("Desktop file verification failed");false }
    }
}

class FileTransferService:Service() {
    override fun onCreate() {
        super.onCreate()
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("file-transfers","File transfers",NotificationManager.IMPORTANCE_LOW).apply { setSound(null,null) })
        val note=Notification.Builder(this,"file-transfers").setSmallIcon(dev.localworkbench.sharing.R.drawable.share_link).setContentTitle("PhoneBridge file transfer")
            .setContentText("Transferring over direct Wi-Fi").setOngoing(true).setOnlyAlertOnce(true).build()
        startForeground(107,note,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,id:Int)=START_NOT_STICKY
}
