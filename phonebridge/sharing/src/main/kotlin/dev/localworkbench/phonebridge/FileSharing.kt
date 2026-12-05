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
import java.io.IOException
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
    private val fileBluetooth=BluetoothFileRadio(app,::incomingBluetooth)
    val bluetoothNearby=combine(bluetooth.receivers,fileBluetooth.nearby){a,b->a+b}.stateIn(app.scope,SharingStarted.Eagerly,emptySet())
    val reachable = combine(directory.reachable, bluetoothNearby) { wifi, ble -> wifi + ble }
        .stateIn(app.scope, SharingStarted.Eagerly, emptySet())
    private var pairKeys: Map<String, ByteArray> = emptyMap()
    private var discoveryKeys: Map<String, ByteArray> = emptyMap()
    private var desktopWait: Job? = null
    private var offeringOverWifi = false
    private var backgroundRunning = false
    private var backgroundRequested = false
    private var requestedRetry:TransferDetails?=null
    private var queuedAttempts=0
    @Volatile private var queuedId=""
    val hasQueuedSelection get()=queuedId.isNotEmpty()
    private var dispatchingQueue=false
    private inline fun dispatchSelected(block:()->Unit) {
        val previous=dispatchingQueue;dispatchingQueue=true
        try{block()}finally{dispatchingQueue=previous}
    }
    private var queuePreflight:Job?=null
    private var queueManuallyStopped=false
    @Volatile private var desktopQueuedUnmetered=false
    val queueBlocksMetered get()=desktopQueuedUnmetered || (hasQueuedSelection && app.prefs.value.transferPolicy.unmetered)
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
    private var waitingForPhone=false
    private var readingFileOffers=0
    fun waitForPhone(value:Boolean) { if(waitingForPhone!=value){waitingForPhone=value;refresh()} }
    val fileRadioInUse get() = personalRadio || (!ui.value.connectingDesktop && (waitingForPhone || readingFileOffers>0 || reserving || savedOfferPending || ui.value.busy || ui.value.preparing || sources.isNotEmpty()))
    fun lookForPersonal(value:Boolean) { if(personalLooking!=value) { personalLooking=value; refresh() } }
    fun personalAvailable() = !fileRadioInUse && nearby() && !app.personalCallInProgress
    suspend fun receivePersonalOffer(peer:ShareContact, grant:ShareGrant, mode:PersonalMode, acknowledge:suspend ()->Boolean) {
        if(!app.personal.canReceive(mode,peer))return
        // Keep the DNS-SD acknowledgement registered even if the sender stops its discovery beacon.
        // The next discovery cycle must see it before either phone takes the radio for the group.
        savedOfferPending=true
        try {
            if(!acknowledge())return
            // A sender already on a desktop group may miss the first DNS-SD scan.
            delay(25_000)
            savedOfferPending=false
            app.personal.beginPhone(peer,grant,mode,false)
        } finally {
            savedOfferPending=false
            refresh()
        }
    }
    suspend fun offerPersonal(peer:ShareContact,g:ShareGrant,mode:PersonalMode):Boolean {
        if(!personalAvailable() || contacts().none { it.key==peer.key }) return false
        val key=pairKeys[peer.key] ?:return false
        if(mode.setting==PersonalMode.CLIP && fileBluetooth.permitted && app.prefs.value.bluetoothDiscovery!=BluetoothDiscovery.OFF) {
            // Only the authenticated invitation uses this channel. Clipboard frames use the direct group.
            // The general saved-phone beacon can precede the invitation listener's first scan.
            // Its connect method waits for a fresh endpoint and authenticates the chosen peer.
            val offered=try {
                fileBluetooth.connect(peer.key,key){socket,ch->
                    fileBluetooth.timed(socket,6500) {
                        ch.writeMetadata(obj("personal" to mode.name,"id" to g.id,"pin" to g.pin,"receipt" to true).toString(),1024)
                        val first=ch.text(128)
                        if(first=="ready/"+g.id) {
                            ch.text("received/"+g.id)
                            val accepted=ch.text(128)=="personal/"+g.id
                            if(accepted)try { ch.text("done/"+g.id) } catch(_:IOException) {}
                            accepted
                        } else first=="personal/"+g.id
                    }
                }
            } catch(e:CancellationException){throw e} catch(e:IOException){false}
            if(offered) {
                android.util.Log.i("PhoneBridgeFiles","Saved phone acknowledged the direct clipboard invitation")
                return true
            }
        }
        val salt=bluetooth.receiverSalt(peer.key)
        offeringOverWifi=true; refresh()
        return try { directory.offer(peer,g,salt,mode) } finally { offeringOverWifi=false; refresh() }
    }
    suspend fun <T> personalGroup(g:ShareGrant,owner:Boolean,use:suspend(ShareRoute)->T):T {
        check(personalAvailable()) { "Wi-Fi Direct is busy. Finish the current transfer or call first." }
        personalRadio=true;directory.stop();bluetooth.configure(emptyMap(),false)
        try {
            app.link.wifi.yieldToFiles()
            val route=radio.open(g,owner)
            android.util.Log.i("PhoneBridgeFiles","Personal Wi-Fi Direct role="+(if(owner)"owner" else "client")+" interface="+route.iface)
            return use(route)
        }
        finally { withContext(NonCancellable) { try { radio.close(g) } finally { personalRadio=false; app.link.wifi.filesFinished();refresh() } } }
    }
    private val seen=mutableMapOf<String,Long>()
    private val folder=File(app.cacheDir,"share-outgoing")
    private val disk=Mutex()
    private data class TapPeer(val peer:ShareContact,val key:ByteArray,val id:String)
    private var tapPeer:TapPeer?=null
    private var tapExpiry:Job?=null
    private var backgroundId=""
    private var backgroundPeer=""
    private fun backgroundOkay(peer:String)=app.prefs.value.backgroundFiles && backgroundRunning && app.ownsShareDiscovery &&
        contacts().any{it.key==peer} && BackgroundFileNotices.visible(app)
    private fun retireBackground(){
        if(backgroundId.isNotEmpty())transfers.current.value?.takeIf{it.id==backgroundId && it.finishedAt!=0L}?.let { BackgroundFileNotices.update(app,it,ui.value.method) }
        backgroundId="";backgroundPeer=""
    }
    @Volatile private var webTransfer:FileHandoff?=null
    private var uploadTransfer=""
    private var servingOnCallLink=false
    private var desktopDownload:ShareDownloads?=null
    private var desktopId=""
    private var desktopLast=0L
    private var desktopPeer=""
    var desktopPlanReply:String="accepted"; private set
    private var verifyingDesktop=false
    private var transferGuard:Job?=null
    init {
        BackgroundFileNotices.channels(app)
        app.scope.launch { combine(transfers.current,app.transferApproval.notificationOperation){d,_->d}.filterNotNull().collect { if(it.id==backgroundId)BackgroundFileNotices.update(app,it,ui.value.method) } }
        folder.mkdirs()
        // Keep only recent, fully staged selections. Restore them only on an explicit Retry.
        folder.listFiles()?.filter{!File(it,"selection.json").isFile || System.currentTimeMillis()-it.lastModified()>7L*24*60*60*1000}?.forEach { it.deleteRecursively() }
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
    fun readyToSend()=(!hasQueuedSelection || dispatchingQueue) && ui.value.files.isNotEmpty() && !ui.value.busy && !ui.value.preparing && !reserving
    private fun canSendSelection():Boolean {
        if(!readyToSend())return false
        val limit=app.prefs.value.fileLimit
        if(sources.size<=limit)return true
        app.notice.value=FileCountExceeded(sources.size,limit).message.orEmpty();return false
    }
    fun canTapReceive()=!personalRadio && foreground && accepting && (nearby() || (app.prefs.value.phoneFileTransport==PhoneFileTransport.ALWAYS && canTapBluetooth())) && app.prefs.value.shareName.isNotBlank() &&
        !ui.value.busy && !reserving && !ui.value.preparing && sources.isEmpty()
    fun setVisible(visible:Boolean,receive:Boolean) {
        if(foreground!=visible || accepting!=receive)android.util.Log.i("PhoneBridgeFiles","Sharing foreground=$visible receiving=$receive")
        foreground=visible;accepting=receive;refresh()
    }
    val bluetoothPermitted get() = bluetooth.permitted
    val fileAccess get()=fileBluetooth.permitted
    val bluetoothCandidates=fileBluetooth.hasCandidates.asStateFlow()
    fun bluetoothReachable(key:String)=fileBluetooth.permitted && key in fileBluetooth.nearby.value
    fun discoveryService(running: Boolean) {
        backgroundRunning = running
        backgroundRequested = running
        refresh()
    }
    private fun bluetoothReceiveWindow() = if (foreground) accepting else
        backgroundRunning && app.prefs.value.bluetoothDiscovery == BluetoothDiscovery.BACKGROUND

    val desktopBeaconAllowed get()=app.ownsShareDiscovery && bluetooth.permitted && app.prefs.value.bluetoothDiscovery!=BluetoothDiscovery.OFF &&
        (foreground || (backgroundRunning && app.prefs.value.bluetoothDiscovery==BluetoothDiscovery.BACKGROUND))

    fun refresh() {
        val p = app.prefs.value
        val background = ShareDiscoveryService.eligible(app, p)
        if(backgroundId.isNotEmpty() && !backgroundOkay(backgroundPeer))cancel()
        val tap=tapPeer
        val fileKeys=if(tap==null)pairKeys else pairKeys+(tap.peer.key to tap.key)
        val fileWindow=(foreground && accepting) || (backgroundRunning && p.backgroundFiles && !personalLooking && BackgroundFileNotices.visible(app))
        val allowRadio=app.ownsShareDiscovery && p.shareName.isNotBlank() && !personalRadio && !ui.value.busy && !ui.value.preparing
        fileBluetooth.configure(fileKeys,allowRadio && fileWindow && sources.isEmpty() && !reserving &&
            (p.bluetoothDiscovery!=BluetoothDiscovery.OFF || p.backgroundFiles || p.phoneFileTransport!=PhoneFileTransport.DIRECT || tap!=null),
            allowRadio && (foreground || hasQueuedSelection) && (sources.isNotEmpty() || (personalLooking && p.bluetoothDiscovery!=BluetoothDiscovery.OFF)) && (p.bluetoothDiscovery!=BluetoothDiscovery.OFF || p.phoneFileTransport!=PhoneFileTransport.DIRECT || tap!=null))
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
            (foreground || hasQueuedSelection || app.link.wifi.returningToDesktop || (background && backgroundRunning))
        val looking = (foreground || hasQueuedSelection) && (sources.isNotEmpty() || personalLooking) && !ui.value.preparing && !ui.value.connectingDesktop
        val desktop = if(enabled && !fileRadioInUse && !app.personalCallInProgress)app.link.wifi.authorizedDesktop else null
        bluetooth.configure(if (enabled) discoveryKeys else emptyMap(),
            enabled && (desktop!=null || looking || (bluetoothReceiveWindow() && sources.isEmpty() && !ui.value.preparing)), looking, desktop)
        val protectWifi=p.phoneFileTransport!=PhoneFileTransport.DIRECT && !personalLooking && !offeringOverWifi
        val legacy = (foreground || hasQueuedSelection) && !protectWifi && (!enabled || !bluetooth.permitted)
        val wifiOffer = enabled && (offeringOverWifi ||
            (bluetoothReceiveWindow() && bluetooth.looking.value.any { it in pairKeys }))
        // The Bluetooth scanner only reports presence. The existing Wi-Fi directory exchanges the signed offer.
        directory.configure(if (ready && !app.link.wifi.returningToDesktop && !ui.value.connectingDesktop && (legacy || (wifiOffer && (!protectWifi || personalLooking) && (foreground || hasQueuedSelection || offeringOverWifi)))) pairKeys else emptyMap(), legacy)
    }
    fun name(value:String) { val n=value.trim();if(n.isNotBlank() && n.toByteArray().size<=48)app.set { it.copy(shareName=n) } }
    fun saveChoice(choice: ContactSaveChoice) {
        val peer = prompt.value ?: return
        if (choice != ContactSaveChoice.ONCE) app.set { it.withShareChoice(choice, peer) }
        prompt.value = null
    }
    fun forget(key:String) { app.set { it.copy(shareContacts=it.shareContacts.filterNot { c->c.key==key },personal=it.personal.copy(clipboardBlocked=it.personal.clipboardBlocked-key)) };refresh() }
    fun rememberPersonal(peer:ShareContact) { offerSave(peer) }
    private fun offerSave(peer:ShareContact) {
        val p=app.prefs.value
        if(!p.hideSavePrompt && digest(peer.key.toByteArray()) !in p.neverSave && contacts().none { it.key==peer.key }) prompt.value=peer
    }
    private fun saveSelection() {
        val dir=staged ?: return
        val list=sources.map{(it.file ?: return).name to it.meta}
        val tmp=File(dir,"selection.tmp");tmp.writeText(wire.encodeToString(list));check(tmp.renameTo(File(dir,"selection.json")))
    }
    fun retrySelection(wanted:List<FileMeta>, previous:TransferDetails?=null):Boolean {
        if(hasQueuedSelection || ui.value.busy || reserving || wanted.size !in 1..app.prefs.value.fileLimit)return false
        if(sources.map{it.meta}==wanted){requestedRetry=previous;return true}
        for(dir in folder.listFiles().orEmpty().filter{it.isDirectory}){
            val list=runCatching { wire.decodeFromString<List<Pair<String,FileMeta>>>(File(dir,"selection.json").readText()) }.getOrNull() ?:continue
            if(list.map{it.second}!=wanted || list.any{!validStageIndex(it.first) || File(dir,it.first).length()!=it.second.size || !File(dir,it.first).isFile}) continue
            if(staged!=null && staged!=dir)return false
            requestedRetry=previous;staged=dir;sources=list.map{ShareSource(it.second,File(dir,it.first))};ui.update{it.copy(files=wanted,status="Choose a receiver to resume")};refresh();return true
        };return false
    }
    fun select(uris:List<Uri>,text:String?=null) {
        if(ui.value.busy || reserving || personalRadio || hasQueuedSelection)return
        requestedRetry=null
        prepare?.cancel()
        staged?.deleteRecursively();sources=emptyList()
        val path=File(folder,UUID.randomUUID().toString());staged=path
        ui.value=ShareView(preparing=true,status="Preparing files…",sequence=ui.value.sequence+1)
        prepare=app.scope.launch {
            try {
                val direct=app.loadedPrefs().enhancedFiles
                sources=withContext(Dispatchers.IO) { stageShares(app,uris,text,path,direct) }
                if(direct)staged=null
                saveSelection()
                ui.update { it.copy(preparing=false,files=sources.map(ShareSource::meta),status="Ready to share") };refresh()
            } catch(e:CancellationException){throw e}
            catch(e:Exception){val message=(e as? FileCountExceeded)?.message ?: "Could not read the selection. Choose the files again."
                ui.update { it.copy(preparing=false,status=message) };if(e is FileCountExceeded)app.notice.value=message}
        }
    }
    fun keepSelected(indices: Set<Int>) {
        if (!readyToSend() || indices.isEmpty() || indices.any { it !in sources.indices }) return
        sources = sources.filterIndexed { index, _ -> index in indices };saveSelection()
        ui.update { it.copy(files = sources.map(ShareSource::meta)) }
    }
    fun clear() { if(ui.value.busy || reserving || hasQueuedSelection)return;requestedRetry=null;prepare?.cancel();staged?.deleteRecursively();staged=null;sources=emptyList()
        ui.value=ShareView(sequence=ui.value.sequence);refresh() }
    private fun queueRegular(target:QueueTarget):Boolean {
        if(hasQueuedSelection || !app.prefs.value.transferPolicy.queueSavedSends)return false
        val selected=selectedForQueue()
        if(selected.isEmpty())return false
        reserving=true;ui.update{it.copy(preparing=true,status="Saving files to the transfer queue…")}
        app.scope.launch {
            try {
                app.transferQueue.enqueue(target,QueuePriority.NORMAL,QueueTiming.READY,0,emptyList(),selected)
                reserving=false;clear()
                android.widget.Toast.makeText(app,"Transfer queued",android.widget.Toast.LENGTH_SHORT).show()
            } catch(e:Exception){
                app.notice.value=e.message ?: "Could not queue the transfer"
            } finally{reserving=false;ui.update{it.copy(preparing=false)};refresh()}
        }
        return true
    }

    fun selectedForQueue():List<ShareSource> = if(readyToSend() && !hasQueuedSelection)sources.toList() else emptyList()

    internal fun queuedRouteMetered(target:QueueTarget,p:Prefs):Boolean {
        if(ui.value.method=="Internet P2P · metered" && hasQueuedSelection)return true
        if(target.kind==QueueDestination.PHONE || !p.enhancedFiles)return false
        val iface=app.enhanced.wiredInterface ?: return false
        return app.link.wifi.meteredInterface(iface)
    }

    internal fun queueUnavailable(target:QueueTarget,p:Prefs):String? {
        if(!app.ownsShareDiscovery)return "Open Share in the companion app"
        if(fileRadioInUse || desktopId.isNotEmpty() || verifyingDesktop || hasQueuedSelection)return "Waiting for the current selection or transfer"
        if(p.shareName.isBlank())return "Set a sharing name on this phone"
        return when {
            target.kind==QueueDestination.PHONE -> if(nearby() || fileBluetooth.permitted)null else "Allow nearby devices in Sharing settings"
            target.kind==QueueDestination.RELAY && !p.enhancedFiles -> "Waiting for the Enhanced file engine"
            p.enhancedFiles && p.filePeer?.let{it.id==target.desktop && it.pin==target.pin}!=true -> "Select the queued desktop in Sharing settings"
            p.enhancedFiles -> runCatching{app.enhanced.endpoint(p);null}.getOrElse{"Waiting for the paired desktop"}
            app.link.authenticated && app.link.peerId!=target.desktop -> "Waiting for the selected desktop"
            !nearby() -> "Allow nearby Wi-Fi in Sharing settings"
            else -> null
        }
    }

    /** The ordinary transfer engine keeps sole ownership of pairing, approval and delivery receipts. */
    internal suspend fun sendQueued(row:QueuedTransfer,payload:List<ShareSource>):QueueResult {
        val p=app.prefs.value
        queueUnavailable(row.target,p)?.let{return QueueResult(reason=it)}
        if(!row.target.trusted(p))return QueueResult(reason="The receiver is no longer paired",review=true)
        queuedId=row.id;queuedAttempts=row.deliveryAttempts;queueManuallyStopped=false;sources=payload;staged=null
        ui.update{it.copy(files=payload.map(ShareSource::meta),status="Preparing queued transfer",method="")}
        val before=transfers.current.value?.id
        try {
            refresh()
            val target=row.target
            when {
                target.kind==QueueDestination.PHONE -> {
                    // Allow saved-peer discovery to acquire an advertisement after a background wake.
                    withTimeoutOrNull(8000){reachable.first{target.id in it}}
                    dispatchSelected {sendSaved(p.shareContacts.first{it.key==target.id})}
                }
                p.enhancedFiles -> dispatchSelected {sendEnhanced(if(target.kind==QueueDestination.RELAY)target.id else "desktop",target.name)}
                else -> dispatchSelected {sendToDesktop(p.peers.first{it.id==target.desktop && it.pin==target.pin})}
            }
            while(reserving || ui.value.busy || desktopWait?.isActive==true)delay(100)
            val record=transfers.current.value?.takeIf{it.id!=before && it.sending}
            if(record?.stage==TransferStage.COMPLETE)return QueueResult(delivered=true)
            val detail=ui.value.status
            // A transfer that reached the data phase but lost its receipt may already be on the receiver.
            val review=queueManuallyStopped || !detail.contains("Waiting for an unmetered") && (detail.contains("verif",true) || detail.contains("declined",true) || detail.contains("could not accept",true) ||
                detail.contains("file limit",true) || (record?.bytes ?: 0)>0)
            return QueueResult(reason=detail,review=review,attempted=record!=null)
        } finally {
            withContext(NonCancellable){
                val preflight=queuePreflight;queuePreflight=null
                preflight?.cancelAndJoin()
                desktopWait?.cancelAndJoin()
                val transfer=job
                if(transfer?.isActive==true){stopTransfer();transfer.join()}
                reserving=false;sources=emptyList();queuedId="";queuedAttempts=0;queueManuallyStopped=false
                ui.update{it.copy(files=emptyList(),busy=false,connectingDesktop=false)}
                refresh()
            }
        }
    }

    private fun preflight(block:suspend CoroutineScope.()->Unit){
        val work=app.scope.launch(block=block)
        if(hasQueuedSelection)queuePreflight=work
    }

    fun nfcRetry() { if(readyToSend())ui.update { it.copy(status="Ready to share · align the backs of both phones") } }
    private fun activityStart() { if(backgroundId.isNotEmpty() && backgroundRunning)return;runCatching { app.startForegroundService(Intent(app,FileTransferService::class.java)) } }
    private fun activityStop() { app.stopService(Intent(app,FileTransferService::class.java)) }
    private fun progress(n:Long) { transfers.count(n); val before=ui.value.bytes;if(n-before>=128*1024 || n<before)ui.update { it.copy(bytes=n) } }
    fun retryNfc() { ui.update { it.copy(retryNfc=false,status="Ready to share") } }
    private suspend fun allowed(owner:Boolean,peer:String,id:String,background:Boolean=false):Boolean {
        val p=app.settings.flow.first()
        if(!(if(owner)p.verifySending else p.verifyReceiving || (background && p.verifyBackgroundFiles)))return true
        if(background && !BackgroundFileNotices.visible(app,BackgroundFileNotices.APPROVAL))return false
        val title=if(owner)"Verify outgoing transfer" else "Verify incoming transfer"
        ui.update {it.copy(status=title)}
        return app.transferApproval.verify(title,if(owner)"Send files to $peer" else "Receive files from $peer",
            (if(owner)"send" else "receive")+"/$id/$peer",fromNotification=background || (owner && hasQueuedSelection && !foreground))
    }
    fun setBackgroundVerification(value:Boolean) {
        if(ui.value.busy || reserving || app.transferApproval.pending.value!=null)return
        app.scope.launch { if(app.transferApproval.verify("Change background verification",
            if(value)"Verify each incoming background transfer" else "Allow background delivery without this extra check","setting/background-files/"+value))
            app.settings.edit {it.copy(verifyBackgroundFiles=value)} }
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
    private fun beginTransfer(id:String, peer:String, sending:Boolean, files:List<FileMeta>) {
        if(transfers.current.value?.let { it.id==id && it.finishedAt==0L }==true)return
        transfers.begin(id,peer,sending,files)
        if(sending) {
            sources.forEach { transfers.probe.preparedHash(it.meta.size,it.preparedHashNanos) }
            val prior=requestedRetry
            if(hasQueuedSelection)transfers.probe.retry("Queued delivery",queuedAttempts)
            else if(prior!=null && prior.peer==peer && prior.files==files)
                transfers.probe.retry("Manual resume",1+(prior.diagnostics?.retries ?: 0))
            requestedRetry=null
        }
    }
    private fun launchTransfer(peer:ShareContact?,g:ShareGrant,route:String,owner:Boolean,approved:Boolean=false,callLink:ShareRoute?=null,
        upload:List<FileMeta>?=null,desktopKey:String=if(peer==null)app.link.peerId else "") {
        val data=sources.toList()
        servingOnCallLink=callLink != null
        reserving=false
        ui.update { it.copy(busy=true,bytes=0,method=route,
            role=if(callLink?.owner ?: owner)"Wi-Fi host" else "Wi-Fi client",
            status=if(callLink != null && !owner)"Receiving from the desktop…" else if(callLink != null)"Sending on the desktop call connection…" else if(owner)"Starting sender’s Wi-Fi group…" else "Joining sender’s Wi-Fi group…") }
        val peerName = peer?.name ?: app.link.desktop?.shareName?.ifBlank { app.link.ui.value.peer } ?: app.link.ui.value.peer
        beginTransfer(g.id, peerName, owner, if (owner) data.map { it.meta } else emptyList())
        directory.stop()
        bluetooth.configure(emptyMap(), false)
        job=app.scope.launch {
            var success=false;var released=false
            suspend fun releaseTemporary(){if(!released && callLink==null){released=true;try{radio.close(g)}finally{app.link.wifi.filesFinished()}}}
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
                    val frequency = if (owner && route == "Paired PC" && g.bands==0) app.link.wifi.frequency else 0
                    app.link.wifi.yieldToFiles()
                    radio.open(g,owner,frequency){transfers.probe.retry("Wi-Fi Direct band fallback")}
                }
                android.util.Log.i("PhoneBridgeFiles","file link method=$route role="+(if(link.owner)"owner" else "client")+" interface="+link.iface+" frequencyMHz="+link.mhz+" local="+link.local.hostAddress+" host="+link.host.hostAddress)
                ui.update { it.copy(status=if(owner)"Sending files…" else "Receiving files…") }
                val hadSaved=peer!=null && contacts().any{it.key==peer.key}
                fun permitted()=(backgroundId.isEmpty() || backgroundOkay(backgroundPeer)) && (peer==null || !hadSaved || contacts().any{it.key==peer.key}) &&
                    (peer!=null || app.prefs.value.peers.any{it.id==desktopKey})
                val web=if(g.version>=3 && app.prefs.value.internetFileHandoff)FileHandoff(app,g,owner,peerName,link,::permitted,
                    {method->ui.update{it.copy(method=method,status=method)}},{runCatching{interrupt?.close()}},releaseNearby=::releaseTemporary) else null
                webTransfer=web
                val files=if(owner) {
                    ShareStream.send(link,g,data,transfers::data,::progress,transfers::reuse,web,transfers.probe){interrupt=it};data.map { it.meta }
                } else ShareStream.receive(app,link,g,transfers::data,::progress,::permitted,transfers::reuse,web,upload,if(upload!=null)"pc/"+desktopKey else g.pin,transfers.probe){interrupt=it}
                success=true
                ui.update { it.copy(bytes=files.sumOf { f->f.size },status=if(owner)"Sent "+count(files.size) else "Saved "+count(files.size)+" to your folders") }
                android.util.Log.i("PhoneBridgeFiles","verified files="+files.size+" method=$route owner="+link.owner)
            } catch(e:CancellationException){ ui.update { it.copy(status=if(e is TimeoutCancellationException)"Sender’s Wi-Fi connection timed out. Try again." else "Transfer cancelled") } }
            catch(e:Exception) {
                android.util.Log.w("PhoneBridgeFiles","Transfer failed: "+e.javaClass.simpleName + if(e is javax.net.ssl.SSLException)" "+e.message?.take(220) else "")
                ui.update { it.copy(status="Transfer failed · "+(e.message?.takeIf { m->m.length<110 } ?: "Connection interrupted")) }
            } finally {
                runCatching { interrupt?.close() };interrupt=null
                transfers.finish(success, ui.value.status)
                if(!success)webTransfer?.abort()
                webTransfer?.close();webTransfer=null;uploadTransfer="";desktopQueuedUnmetered=false
                retireBackground()
                servingOnCallLink=false
                releaseTemporary()
                if(owner && success){sources=emptyList();staged?.deleteRecursively();staged=null}
                ui.update { it.copy(busy=false,files=sources.map(ShareSource::meta)) };job=null;activityStop();refresh()
            }
        }
    }
    private fun count(n:Int)=if(n==1)"1 file" else "$n files"
    fun sendPhone(peer:ShareContact,g:ShareGrant,method:String) {
        if(!canSendSelection())return
        launchTransfer(peer,g,method,true)
    }
    internal fun canReceiveSaved(viaBluetooth: Boolean): Boolean {
        if(personalRadio || !foreground || app.prefs.value.phoneFileTransport==PhoneFileTransport.ALWAYS)return false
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
            if (!foreground || !accepting || app.prefs.value.phoneFileTransport==PhoneFileTransport.ALWAYS) return
            if (viaBluetooth && app.prefs.value.bluetoothDiscovery == BluetoothDiscovery.OFF) return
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

    private fun tapGrant(peer:ShareContact,id:String,key:ByteArray){
        tapExpiry?.cancel();tapPeer=TapPeer(peer,key,id);refresh()
        tapExpiry=app.scope.launch {delay(95_000);if(tapPeer?.id==id){tapPeer=null;refresh()}}
    }
    fun canTapBluetooth()=fileBluetooth.permitted && app.ownsShareDiscovery
    fun acceptBluetoothTap(peer:ShareContact,g:ShareGrant,key:ByteArray):Boolean {
        if(!canTapReceive() || !canTapBluetooth())return false
        tapGrant(peer,g.id,key);return true
    }
    fun sendBluetoothTap(peer:ShareContact,g:ShareGrant,key:ByteArray) {
        if(!canSendSelection())return
        tapGrant(peer,g.id,key);sendModern(peer,g)
    }
    private fun verifiedPeer(peer:String,id:String)=contacts().any{it.key==peer} || tapPeer?.let{it.id==id && it.peer.key==peer}==true
    private fun beginModern(id:String,peer:String,owner:Boolean,files:List<FileMeta>,method:String){
        reserving=true;ui.update{it.copy(busy=true,bytes=0,status="Waiting for approval or connection",method=method,role=if(owner)"Sender" else "Receiver")}
        beginTransfer(id,peer,owner,files);activityStart();refresh()
    }
    private fun finishModern(ok:Boolean,message:String,owner:Boolean){
        transfers.finish(ok,message);retireBackground()
        if(ok && owner){sources=emptyList();staged?.deleteRecursively();staged=null}
        ui.update{it.copy(busy=false,bytes=transfers.current.value?.bytes ?: 0,files=sources.map(ShareSource::meta),status=message)}
        tapPeer=null;tapExpiry?.cancel();reserving=false;interrupt=null;job=null;activityStop();refresh()
    }
    private suspend fun incomingBluetooth(keyId:String,socket:android.bluetooth.BluetoothSocket,ch:SavedFileChannel) {
        if(reserving || ui.value.busy || personalRadio || ui.value.preparing || sources.isNotEmpty())return
        readingFileOffers++
        val metadata=try { fileBluetooth.timed(socket,120_000){ch.readMetadata(MANIFEST_BYTES)} }
            finally { readingFileOffers-- }
        val packet=wire.parseToJsonElement(metadata).jsonObject
        if("personal" in packet) {
            if(metadata.length>1024 || !foreground || app.prefs.value.bluetoothDiscovery==BluetoothDiscovery.OFF)return
            val mode=PersonalMode.entries.find{it.name==packet.s("personal") && it.setting==PersonalMode.CLIP} ?:return
            val peer=contacts().singleOrNull{it.key==keyId} ?:return
            val key=pairKeys[keyId] ?:return
            if(!app.personal.canReceive(mode,peer))return
            val grant=ShareKeys.grant(key,packet.s("id"),packet.s("pin"))
            val receipt=packet.b("receipt")
            if(receipt && !fileBluetooth.timed(socket,6000) {
                ch.text("ready/"+grant.id)
                ch.text(128)=="received/"+grant.id
            })return
            val accepted=app.personal.beginPhone(peer,grant,mode,false)
            fileBluetooth.timed(socket,6000) {
                ch.text((if(accepted)"personal/" else "declined/")+grant.id)
                // A controller may discard the last queued L2CAP frame when its writer closes.
                // Hold the socket until the sender reads the answer, including older senders that close after reading it.
                if(accepted)try { ch.text(128) } catch(_:IOException) {}
            }
            return
        }
        val offer=wire.decodeFromJsonElement<SavedFileOffer>(packet)
        val limit=app.loadedPrefs().fileLimit
        if(offer.files.size>limit){fileBluetooth.timed(socket,6000){ch.text("limit/"+limit)};return}
        checkManifest(offer.files,limit);require(offer.files.all { it.hash.matches(Regex("[a-f0-9]{64}")) })
        val tap=tapPeer?.takeIf{it.peer.key==keyId && it.id==offer.id}
        val peer=contacts().find{it.key==keyId} ?: tap?.peer ?: return
        val key=pairKeys[keyId] ?: tap?.key ?: return
        val grant=ShareKeys.grant(key,offer.id,offer.pin).copy(version=offer.version.coerceIn(1,3),bands=offer.bands and ShareRadio.capabilities(app))
        if(reserving || ui.value.busy || personalRadio || ui.value.preparing || sources.isNotEmpty())return
        val bg=!foreground || !accepting
        if(bg && (!backgroundOkay(keyId) || tap!=null || personalLooking))return
        seen.entries.removeAll{SystemClock.elapsedRealtime()-it.value>180_000}
        if(seen.putIfAbsent(offer.id,SystemClock.elapsedRealtime())!=null)return
        val slow=useBluetooth(offer.policy,app.prefs.value.phoneFileTransport,bg)
        if(!slow && (!nearby() || app.personalCallInProgress))return
        val method=if(slow)"Bluetooth" else "Wi-Fi Direct"
        if(bg){backgroundId=offer.id;backgroundPeer=keyId}
        job=currentCoroutineContext()[Job];interrupt=socket
        android.util.Log.i("PhoneBridgeFiles","Authenticated phone file offer; background="+bg+" transport="+method)
        beginModern(offer.id,peer.name,false,offer.files,method)
        var handed=false;var ok=false;var message="Transfer interrupted"
        try {
            if(!allowed(false,peer.name,grant.id,bg)){message="Verification incomplete. No files were received.";return}
            if(!verifiedPeer(keyId,offer.id) || (bg && !backgroundOkay(keyId)) || (!bg && !foreground)) {
                message="Permission to receive was withdrawn";return
            }
            if(tap!=null){tapExpiry?.cancel();offerSave(peer)}
            fileBluetooth.timed(socket,6000){ch.text((if(slow)"bluetooth/" else "direct/")+(if(bg)"background/" else "foreground/")+offer.id+(if(offer.version>=3)"/3-"+grant.bands else if(offer.version>=2)"/2" else ""))}
            if(fileBluetooth.timed(socket,12_000){ch.text(128)}!="start/"+offer.id)return
            if(!verifiedPeer(keyId,offer.id) || (bg && !backgroundOkay(keyId)) || (!bg && !foreground))return
            if(!slow && app.prefs.value.phoneFileTransport.wantsBluetooth(bg))return
            if(slow){
                ui.update{it.copy(status="Receiving files over Bluetooth…")};transfers.probe.route("Bluetooth L2CAP");transfers.data(offer.files)
                BluetoothFileData.receive(app,socket,ch,offer,::progress,transfers::reuse,transfers.probe){verifiedPeer(keyId,offer.id) && (!bg || backgroundOkay(keyId))}
                ok=true;message="Saved "+count(offer.files.size)+" to your folders"
            }else{
                fileBluetooth.timed(socket,6000){ch.text("joining/"+grant.id)}
                // Wait for the peer to drain the handoff reply before closing the Bluetooth socket.
                runCatching {fileBluetooth.timed(socket,3500){ch.text(128)}};currentCoroutineContext().ensureActive()
                if(bg && !backgroundOkay(keyId))return
                interrupt=null;handed=true;tapPeer=null
                launchTransfer(peer,grant,"Wi-Fi Direct",false,approved=true)
            }
        } catch(e:CancellationException){message="Transfer cancelled";throw e}
        catch(e:Exception){android.util.Log.i("PhoneBridgeFiles","Incoming Bluetooth transfer stopped: "+e.javaClass.simpleName);message="Connection interrupted. No delivery was confirmed."}
        finally { if(!handed)finishModern(ok,message,false) }
    }
    private fun sendModern(peer:ShareContact,tapped:ShareGrant?=null) {
        if(!fileBluetooth.permitted){ui.update{it.copy(status="Allow Nearby devices for Bluetooth file transfers in Share settings.")};return}
        val key=pairKeys[peer.key] ?: tapPeer?.takeIf{it.id==tapped?.id}?.key ?: return
        val grant=tapped ?: ShareKeys.grant(key)
        reserving=true;ui.update{it.copy(status="Contacting "+peer.name+"…")};refresh()
        val files=sources.toList()
        job=app.scope.launch(start=CoroutineStart.LAZY){
            var began=false;var handed=false;var ok=false;var message="Saved phone is not available for a Bluetooth connection."
            try{
                if(!allowed(true,peer.name,grant.id)){message="Verification incomplete. Files were not sent.";return@launch}
                if(fileBluetooth.nearby.value.none{it==peer.key}) {
                    if(withTimeoutOrNull(18_000){fileBluetooth.hasCandidates.first{it}}==null)return@launch
                }
                fileBluetooth.connect(peer.key,key){socket,ch->
                    interrupt=socket;began=true;beginModern(grant.id,peer.name,true,files.map{it.meta},"Connecting")
                    val policy=if(tapped!=null)PhoneFileTransport.ALWAYS else app.prefs.value.phoneFileTransport
                    val offer=SavedFileOffer(grant.id,grant.pin,policy,files.map{it.meta},version=3,bands=ShareRadio.capabilities(app))
                    fileBluetooth.timed(socket,120_000){ch.writeMetadata(wire.encodeToString(offer),MANIFEST_BYTES)}
                    val response=fileBluetooth.timed(socket,80_000){ch.text(128)}
                    receiverFileLimit(response)?.let { throw FileCountExceeded(files.size,it,true) }
                    val reply=response.split('/')
                    require((reply.size==3 || (reply.size==4 && (reply[3]=="2" || reply[3].matches(Regex("3-[0-3]"))))) && reply[2]==grant.id && reply[0] in setOf("bluetooth","direct") && reply[1] in setOf("background","foreground"))
                    val slow=reply[0]=="bluetooth";val bg=reply[1]=="background"
                    require(slow || (!policy.wantsBluetooth(bg) && nearby() && !app.personalCallInProgress))
                    check(verifiedPeer(peer.key,grant.id))
                    if(tapped!=null){tapExpiry?.cancel();offerSave(peer)}
                    fileBluetooth.timed(socket,6000){ch.text("start/"+grant.id)}
                    if(slow){
                        ui.update{it.copy(status="Sending files over Bluetooth…",method="Bluetooth")};transfers.probe.route("Bluetooth L2CAP");transfers.data(offer.files)
                        BluetoothFileData.send(socket,ch,grant.id,files,::progress,reply.size==4,transfers::reuse,transfers.probe);ok=true;message="Sent "+count(files.size)
                    }else{
                        check(fileBluetooth.timed(socket,8000){ch.text(128)}=="joining/"+grant.id)
                        fileBluetooth.timed(socket,3500){ch.text("switch/"+grant.id)}
                        interrupt=null;handed=true;tapPeer=null
                        launchTransfer(peer,grant.copy(version=if(reply.getOrNull(3)?.startsWith("3-")==true)3 else 2,bands=(reply.getOrNull(3)?.substringAfter("-","")?.toIntOrNull() ?: 0) and offer.bands),"Wi-Fi Direct",true,approved=true)
                    }
                }
            }catch(e:CancellationException){message="Transfer cancelled";throw e}
            catch(e:Exception){android.util.Log.i("PhoneBridgeFiles","Outgoing Bluetooth transfer stopped: "+e.javaClass.simpleName);message=(e as? FileCountExceeded)?.message ?: if(files.size>LEGACY_FILE_LIMIT)"The batch was not confirmed. Check the receiver’s file limit and that both phones are updated." else "Transfer was declined or interrupted. No delivery was confirmed."}
            finally {
                if(!handed){
                    if(began)finishModern(ok,message,true)
                    else {tapPeer=null;reserving=false;job=null;ui.update{it.copy(status=message)};refresh()}
                }
            }
        };job?.start()
    }

    fun sendSaved(peer:ShareContact) {
        if(!canSendSelection() || contacts().none { it.key==peer.key })return
        if(queueRegular(QueueTarget(QueueDestination.PHONE,peer.key,peer.name)))return
        if(peer.key in fileBluetooth.nearby.value || app.prefs.value.phoneFileTransport!=PhoneFileTransport.DIRECT ||
            (fileBluetooth.hasCandidates.value && peer.key !in reachable.value)){sendModern(peer);return}
        if(fileBluetooth.permitted && peer.key in bluetooth.receivers.value){
            reserving=true;ui.update{it.copy(status="Contacting "+peer.name+"…")};refresh()
            preflight {
                val modern=withTimeoutOrNull(8500){fileBluetooth.nearby.first{peer.key in it}}!=null
                reserving=false
                if(ui.value.busy || sources.isEmpty() || contacts().none{it.key==peer.key})return@preflight
                if(modern || app.prefs.value.phoneFileTransport!=PhoneFileTransport.DIRECT)sendModern(peer) else sendLegacy(peer)
            }
        }else sendLegacy(peer)
    }
    private fun sendLegacy(peer:ShareContact) {
        reserving=true;ui.update { it.copy(status="Contacting "+peer.name+"…") }
        preflight {
            val g=runCatching { ShareKeys.grant(ShareKeys.pair(peer.key)) }.getOrNull()
            if(g!=null && !allowed(true,peer.name,g.id)){reserving=false;declined(true);return@preflight}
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
            if(accepted && g!=null) launchTransfer(peer,g.copy(version=directory.agreedVersion,bands=directory.agreedBands),if(discoverySalt!=null)"Bluetooth discovery" else "Saved device",true,approved=true)
            else {reserving=false;ui.update { it.copy(status="Device is no longer reachable") };refresh()}
        }
    }
    fun sendEnhanced(target:String,name:String) {
        if(!canSendSelection()) return
        app.prefs.value.filePeer?.let{pc->
            val kind=if(target=="desktop")QueueDestination.DESKTOP else QueueDestination.RELAY
            if(queueRegular(QueueTarget(kind,if(target=="desktop")pc.id else target,name,pc.id,pc.pin)))return
        }
        val files=sources.toList()
        enhancedTransfer(name,files.map{it.meta},true) { api ->
            api.upload(files,target,::progress,probe=transfers.probe)
        }
    }
    fun receiveEnhanced(offer:FileOffer) {
        if(!foreground || !accepting || sources.isNotEmpty() || app.enhanced.inbox.value?.offer?.id!=offer.id)return
        enhancedTransfer(offer.name,offer.files,false) { api ->
            api.download(app,offer,::progress,transfers.probe){app.prefs.value.enhancedFiles && app.prefs.value.filePeer==api.peer}
        }
    }
    private fun enhancedTransfer(name:String,files:List<FileMeta>,sending:Boolean,body:suspend(FileEndpoint)->Unit) {
        if(!app.prefs.value.enhancedFiles || reserving || ui.value.busy || ui.value.preparing || personalRadio)return
        val id=UUID.randomUUID().toString()
        ui.update{it.copy(busy=true,bytes=0,method=if(app.enhanced.usb.port.value!=0)"USB cable" else "Local network",role="")}
        beginTransfer(id,name,sending,files)
        job=app.scope.launch {
            var success=false
            var detail="Transfer cancelled"
            try {
                checkManifest(files,app.loadedPrefs().fileLimit)
                val api=app.enhanced.endpoint(app.prefs.value)
                if(sending && hasQueuedSelection && queueBlocksMetered && api.wiredInterface?.let(app.link.wifi::meteredInterface)==true)
                    error("Waiting for an unmetered transfer connection")
                check(allowed(sending,name,id)){"Verification incomplete"}
                transfers.probe.route(api.path.name,api.path.iface,api.path.mhz ?: 0)
                activityStart();transfers.data(files)
                body(api)
                success=true;detail=if(sending)"Receiver confirmed delivery" else "Saved "+count(files.size)+" to your folders"
                if(sending){sources=emptyList();staged?.deleteRecursively();staged=null}
            } catch(e:CancellationException){throw e}
            catch(e:Exception){detail=e.message?.take(150) ?: "Transfer interrupted"}
            finally {
                transfers.finish(success,detail);ui.update{it.copy(busy=false,status=detail,files=sources.map{f->f.meta})}
                job=null;activityStop();refresh()
            }
        }
    }
    fun sendToDesktop(peer: Peer) {
        if (app.link.authenticated && app.link.peerId == peer.id) { sendDesktop(); return }
        if (!readyToSend() || !isSavedDesktop(peer)) return
        if(queueRegular(QueueTarget(QueueDestination.DESKTOP,peer.id,peer.name,peer.id,peer.pin)))return
        if (app.link.authenticated) {
            ui.update { it.copy(status="Disconnect the current desktop to send to " + peer.name) }
            return
        }
        reserving=true
        ui.update { it.copy(connectingDesktop=true, status="Connecting to " + peer.name + ". If Android shows a Wi-Fi Direct invitation from this PC, accept it.") }
        refresh()
        desktopWait=app.scope.launch {
            val connected = try {
                app.settings.edit { prefs ->
                    if (prefs.peers.any { it.id == peer.id && it.pin == peer.pin }) prefs.copy(active=peer.id,enabled=true) else prefs
                }
                if (!isSavedDesktop(peer)) false else {
                    app.link.start(peer.id)
                    app.link.wifi.requestSavedDesktop(peer.id)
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
            if (connected && app.link.peerId == peer.id) dispatchSelected {sendDesktop()}
            else ui.update { it.copy(status=peer.name + " could not connect over Wi-Fi Direct. Tap to retry.") }
        }
    }
    fun cancelDesktopWait() {
        desktopWait?.cancel()
        ui.update { it.copy(status="Ready to share") }
    }
    private fun isSavedDesktop(peer: Peer) = app.prefs.value.peers.any { it.id == peer.id && it.pin == peer.pin }

    fun sendDesktop() {
        if(!canSendSelection() || !app.link.authenticated)return
        app.prefs.value.peers.find{it.id==app.link.peerId}?.let{pc->if(queueRegular(QueueTarget(QueueDestination.DESKTOP,pc.id,pc.name,pc.id,pc.pin)))return}
        val remote=(app.link.desktop?.maxFiles ?: LEGACY_FILE_LIMIT).coerceIn(1,SHARE_MAX_FILES)
        if(sources.size>remote){app.notice.value=FileCountExceeded(sources.size,remote,true).message.orEmpty();return}
        reserving=true;ui.update { it.copy(status="Offering the files over Wi-Fi Direct…") }
        preflight {
            val sharedBands=ShareRadio.capabilities(app) and (app.link.desktop?.fileBands ?: 0)
            val g=ShareKeys.grant(ShareKeys.randomBytes(32)).copy(version=3,bands=sharedBands)
            val id=app.link.peerId
            val name=app.link.desktop?.shareName?.ifBlank {app.link.ui.value.peer} ?:app.link.ui.value.peer
            if(!allowed(true,name,g.id)){reserving=false;declined(true);return@preflight}
            if(!app.link.authenticated || app.link.peerId!=id){reserving=false;ui.update {it.copy(status="Desktop disconnected")};return@preflight}
            val prefs=app.prefs.value
            val callLink=app.link.wifi.route
            val operation=if (callLink != null) "share.connectedOffer" else "share.p2pOffer"
            val grant=JsonObject(wire.encodeToJsonElement(g).jsonObject + ("frequency" to JsonPrimitive(if(callLink==null && g.bands!=0)0 else app.link.wifi.frequency)))
            val ok=app.link.confirmed(Frame(operation,obj("grant" to grant,"name" to prefs.shareName)),5000)
            if(ok && app.link.authenticated && app.link.peerId==id && (callLink == null || app.link.wifi.route == callLink))
                launchTransfer(null,g,"Paired PC",true,approved=true,callLink=callLink)
            else {reserving=false;ui.update { it.copy(status="The desktop could not accept this transfer") }}
        }
    }
    fun cancel() {
        if(hasQueuedSelection){queueManuallyStopped=true;queuePreflight?.cancel();desktopWait?.cancel();if(job==null)reserving=false}
        stopTransfer()
    }
    private fun stopTransfer() { webTransfer?.abort();job?.cancel();runCatching { interrupt?.close() };if(desktopId.isNotBlank())desktopLost() }
    fun desktopLost(){
        if(servingOnCallLink) { if(webTransfer?.armed!=true)job?.cancel();runCatching { interrupt?.close() } }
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
                desktopPlanReply="unavailable"
                if(app.prefs.value.enhancedFiles || hasQueuedSelection || ui.value.busy || reserving || app.prefs.value.shareName.isBlank())return@withLock false
                val files=wire.decodeFromJsonElement<List<FileMeta>>(p.getValue("files"))
                val limit=app.loadedPrefs().fileLimit
                if(files.size>limit){desktopPlanReply="limit/"+limit;return@withLock false}
                checkManifest(files,limit)
                reserving=true;verifyingDesktop=true
                try {
                    if(!allowed(false,app.link.ui.value.peer,id)){declined(false);return@withLock false}
                    if(!app.link.current(peer,generation))return@withLock false
                } finally {reserving=false;verifyingDesktop=false}
                val existing=app.link.wifi.route
                if(p.b("webStream") && app.prefs.value.internetFileHandoff && existing!=null && files.all{it.hash.matches(Regex("[a-f0-9]{64}"))}){
                    val g=ShareKeys.grant(ShareKeys.randomBytes(32),id).copy(version=3)
                    desktopPlanReply="upload3/"+wire.encodeToString(g);uploadTransfer=id
                    desktopQueuedUnmetered=p.b("queuedUnmetered")
                    launchTransfer(null,g,"Paired PC",false,approved=true,callLink=existing,upload=files,desktopKey=peer)
                    return@withLock true
                }
                desktopId=id;desktopPeer=peer;desktopPlanReply="accepted"
                ui.update { it.copy(busy=true,status="Receiving from "+app.link.ui.value.peer+"…",bytes=0,method="Paired PC",role="Wi-Fi client") }
                transfers.begin(id, app.link.desktop?.shareName?.ifBlank { app.link.ui.value.peer } ?: app.link.ui.value.peer, false, files)
                transfers.probe.route("Desktop control TCP",existing?.iface.orEmpty(),existing?.mhz?.takeIf{it>0} ?: app.link.wifi.frequency)
                app.link.observeDesktopTransfer(transfers.probe)
                desktopDownload=ShareDownloads(app,files,"pc/"+peer,transfers.probe)
                transfers.data(files)
                if(p.l("version")>=2){
                    val cursors=withContext(Dispatchers.IO){desktopDownload!!.prepare()};transfers.reuse(cursors)
                    desktopPlanReply="resume2/"+wire.encodeToString(cursors)
                }
                directory.stop();bluetooth.configure(emptyMap(),false);activityStart()
                transferGuard=app.scope.launch { while(desktopId==id){ delay(5000);if(SystemClock.elapsedRealtime()-desktopLast>30_000){desktopLost();break} } }
            } else {
                if(type=="share.abort" && uploadTransfer==id){cancel();return@withLock true}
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
                    "share.commit"->{withContext(Dispatchers.IO){dest.commit()};closeDesktop("Saved "+count(dest.files.size)+" to your folders",true)}
                    "share.abort"->closeDesktop("Desktop transfer cancelled")
                    else->return@withLock false
                }
            }
            desktopLast=SystemClock.elapsedRealtime();true
        } catch(e:Exception){ if(desktopId.isNotBlank())closeDesktop("Desktop file verification failed");false }
    }
}

class FileTransferService:Service() {
    private var updates:Job?=null
    override fun onCreate() {
        super.onCreate()
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("file-transfers","File transfers",NotificationManager.IMPORTANCE_LOW).apply { setSound(null,null) })
        val builder=Notification.Builder(this,"file-transfers").setSmallIcon(dev.localworkbench.sharing.R.drawable.share_link).setContentTitle("PhoneBridge file transfer")
            .setContentText("Preparing transfer").setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
        startForeground(107,builder.build(),android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val app=application as SharingApplication
        updates=app.scope.launch { app.sharing.transfers.current.filterNotNull().collect { d->
            if(d.finishedAt==0L){
                val percent=if(d.total>0)(d.bytes*100/d.total).toInt().coerceIn(0,100) else 0
                val info=listOfNotNull(app.sharing.ui.value.method.takeIf{it.isNotBlank()},bitRateText(d.bitsPerSecond)).joinToString(" · ")
                nm.notify(107,builder.setContentTitle(if(d.sending)"Sending to "+d.peer else "Receiving from "+d.peer)
                    .setContentText(info).setProgress(100,percent,d.stage!=TransferStage.TRANSFERRING || d.total==0L).build())
            }
        } }
    }
    override fun onDestroy(){updates?.cancel();super.onDestroy()}
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,id:Int)=START_NOT_STICKY
}
