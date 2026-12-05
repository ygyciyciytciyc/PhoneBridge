package dev.localworkbench.phonebridge

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.localworkbench.sharing.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private enum class Page(val title: String) {
    FOLDER("Desktop folder"), LOCATION("Location"), CONTACT("Contact card"), CLIPBOARD("Clipboard"), HOME(""), PICK("Select files"), NEARBY("Send to nearby device"), RECEIVE("Receive files"),
    QUEUE("Transfer queue"), POLICIES("Transfer policies"), TRANSFER("Transfer"), DIAGNOSTICS("Diagnostics"), HISTORY("Transfers"), DEVICES("Devices"), SETTINGS("Sharing settings")
}
private val roots = listOf(Page.HOME, Page.HISTORY, Page.DEVICES)
private fun topIcon(page: Page) = when(page) {
    Page.HOME -> R.drawable.share_home
    Page.HISTORY -> R.drawable.share_transfers
    else -> R.drawable.share_devices
}

@Composable fun ShareExperience(a: ShareExperienceActivity) {
    val app = a.app
    FileCostDialog(app)
    val queue=app.transferQueue
    LaunchedEffect(a.resumed){if(a.resumed)while(true){queue.wakeForeground();kotlinx.coroutines.delay(3000)}}
    val share = app.sharing
    val ui by share.ui.collectAsState()
    val prefs by app.prefs.collectAsState()
    val link by app.link.ui.collectAsState()
    val current by share.transfers.current.collectAsState()
    val history by share.transfers.recent.collectAsState()
    val online by share.reachable.collectAsState()
    val bluetooth by share.bluetoothNearby.collectAsState()
    val bluetoothCandidates by share.bluetoothCandidates.collectAsState()
    val notice by app.notice.collectAsState()
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var detail by rememberSaveable { mutableStateOf("") }
    var diagnosticsFromTransfer by rememberSaveable { mutableStateOf(false) }
    var seen by rememberSaveable { mutableStateOf(current?.takeIf { it.finishedAt != 0L }?.id.orEmpty()) }
    var selectionSeen by rememberSaveable { mutableIntStateOf(if(a.transfersRequested || a.settingsRequested)ui.sequence else -1) }
    val loaded by produceState(false) { app.settings.flow.first(); value=true }
    val armed by app.personal.armed.collectAsState()
    val personalBusy by app.personal.busy.collectAsState()
    val personalNav by app.personal.navigate.collectAsState()
    val personalApproval by app.personal.approval.collectAsState()
    val live by app.personal.location.view.collectAsState()
    fun personalPage(m:PersonalMode)=when(m.setting){PersonalMode.LOCATION->Page.LOCATION;PersonalMode.CONTACT->Page.CONTACT;else->Page.CLIPBOARD}
    val mode=when(page){Page.LOCATION->PersonalMode.LOCATION;Page.CONTACT->PersonalMode.CONTACT;Page.CLIPBOARD->PersonalMode.CLIP;else->null}
    LaunchedEffect(a.personalPage,personalNav) { (a.personalPage ?: personalNav)?.let { page=personalPage(it);a.personalPage=null;app.personal.navigate.value=null } }
    val active = current?.takeIf { it.finishedAt == 0L }
    val nearby = share.nearby()
    val hub=app.enhanced
    val inbox by hub.inbox.collectAsState()
    val usbPort by hub.usb.port.collectAsState()
    val hubStatus by hub.status.collectAsState()
    LaunchedEffect(a.resumed,prefs.enhancedFiles,prefs.fileLimit,prefs.filePeer,prefs.fileAddresses,prefs.transferPolicy.preferWired,usbPort){
        if(!prefs.enhancedFiles){hub.reset();hub.usb.close();return@LaunchedEffect}
        if(a.resumed)while(true){hub.poll(prefs);kotlinx.coroutines.delay(3000)}
    }
    val enhancedAvailable=prefs.enhancedFiles && (usbPort!=0 || inbox!=null)
    val fileNearby = enhancedAvailable || nearby || (share.fileAccess && prefs.phoneFileTransport!=PhoneFileTransport.DIRECT)
    fun requestPickerAccess(){
        if(prefs.enhancedFiles && !app.localNetworkAllowed && usbPort==0){a.requestNearby();return}
        if(enhancedAvailable)return
        if(prefs.phoneFileTransport!=PhoneFileTransport.DIRECT){if(!share.fileAccess)a.requestFileAccess(false)}
        else if(!nearby || (prefs.hasSharePeers && !share.fileAccess && prefs.bluetoothDiscovery!=BluetoothDiscovery.OFF))a.requestDiscovery(prefs.bluetoothDiscovery)
    }
    val back: () -> Unit = {
        if (page == Page.NEARBY && ui.connectingDesktop) share.cancelDesktopWait()
        page = when(page) {
            Page.DIAGNOSTICS -> if(diagnosticsFromTransfer) Page.TRANSFER else Page.HISTORY
            Page.POLICIES -> Page.QUEUE
            Page.NEARBY -> Page.PICK
            Page.TRANSFER -> if(detail.isNotEmpty() || active != null) Page.HISTORY else Page.HOME
            else -> Page.HOME
        }
        if(page!=Page.TRANSFER)detail=""
    }
    LaunchedEffect(a.settingsRequested) { if(a.settingsRequested) { page=Page.SETTINGS; a.settingsRequested=false } }
    LaunchedEffect(a.transfersRequested) { if(a.transfersRequested){page=if(current?.finishedAt==0L)Page.TRANSFER else Page.HISTORY;a.transfersRequested=false} }
    BackHandler(enabled=page != Page.HOME, onBack=back)
    LaunchedEffect(ui.sequence,ui.preparing,ui.files.isEmpty()) {
        if(!share.hasQueuedSelection && ui.sequence != selectionSeen && (ui.files.isNotEmpty() || ui.preparing)) {
            selectionSeen=ui.sequence; page=Page.PICK; detail=""
        }
    }
    LaunchedEffect(current?.id, current?.stage) {
        current?.let { record->
            if(record.id!=seen){
                seen=record.id
                if(page !in setOf(Page.QUEUE,Page.POLICIES,Page.DIAGNOSTICS)){detail="";page=Page.TRANSFER}
            }
        }
    }
    LaunchedEffect(a.resumed,page,prefs.shareName,ui.busy,ui.preparing,ui.files,ui.retryNfc,a.accessVersion,armed,personalBusy,prefs.personal) {
        if(!a.resumed || !app.transferApproval.isResumed(a)) return@LaunchedEffect
        val receive=page in setOf(Page.HOME,Page.RECEIVE,Page.DEVICES,Page.HISTORY,Page.DIAGNOSTICS)
        app.personal.screen(mode, page==Page.HOME || page==Page.RECEIVE)
        share.setVisible(true,receive || (mode!=null && armed==null))
        if(mode==PersonalMode.CONTACT && armed==PersonalMode.CONTACT && !personalBusy && nearby) {
            val paired=share.contacts().singleOrNull()
            if(paired!=null) {
                // A saved pair can choose opposite initial NFC roles without another prompt.
                a.nfc.update(if(ShareKeys.publicKey<paired.key)3 else 1);kotlinx.coroutines.delay(7500)
            }
            while(true) { a.nfc.update(1);kotlinx.coroutines.delay(kotlin.random.Random.nextLong(800,1500));a.nfc.update(3);kotlinx.coroutines.delay(kotlin.random.Random.nextLong(550,1100)) }
        }
        a.nfc.update(when {
            (!fileNearby || (mode!=null && !nearby)) || prefs.shareName.isBlank() || ui.busy -> 0
            personalBusy -> 0
            mode!=null && armed in listOf(PersonalMode.LOCATION,PersonalMode.PIN) -> 3
            mode==PersonalMode.LOCATION -> 1
            page==Page.NEARBY && share.readyToSend() && !ui.retryNfc -> 2
            share.canTapReceive() -> 1
            else -> 0
        })
    }
    // Keep an explicit receive window open across a transient system dialog. The
    // paired desktop may keep its current link, but must not start a competing one.
    DisposableEffect(page,a.started) {
        if(page==Page.RECEIVE && a.started)share.waitForPhone(true)
        onDispose { if(page==Page.RECEIVE)share.waitForPhone(false) }
    }
    DisposableEffect(page, a.resumed,armed) {
        val waitingForTap = a.resumed && (page in setOf(Page.NEARBY, Page.RECEIVE) || (mode!=null && armed!=null))
        if (waitingForTap) a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (waitingForTap) a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    MaterialTheme(colorScheme=ShareScheme) {
        Surface(color=ShareBg,modifier=Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
                    SharePageFrame(page==Page.PICK || page==Page.NEARBY,if(page==Page.PICK) "Send files" else if(page==Page.NEARBY) "Nearby devices" else page.title,
                        if(page in roots)null else back,if(page==Page.HOME) ({ page=Page.SETTINGS }) else null) {
                    when(page) {
                        Page.HOME -> {
                            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                                verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                                Radar(Modifier.widthIn(max=206.dp).fillMaxWidth(.88f))
                                Spacer(Modifier.height(20.dp))
                                Text("PhoneBridge Share",fontSize=29.sp,lineHeight=35.sp,fontWeight=FontWeight.Bold,
                                    letterSpacing=(-.7).sp,textAlign=TextAlign.Center)
                                Text("Send and receive files with\nnearby devices.",Modifier.padding(top=10.dp),
                                    fontSize=16.sp,lineHeight=23.sp,color=ShareMuted,textAlign=TextAlign.Center)
                            }
                            if(active!=null)TextButton(onClick={detail="";page=Page.TRANSFER}){Text("View current transfer")}
                            Spacer(Modifier.height(12.dp))
                            ShareButton("Send files",R.drawable.share_send,enabled=active==null) { page=Page.PICK; if(ui.files.isEmpty())a.pick() }
                            Spacer(Modifier.height(12.dp))
                            ShareButton("Receive files",R.drawable.share_receive,false,enabled=active==null) {
                                if(ui.files.isNotEmpty() || ui.preparing) share.clear()
                                page=Page.RECEIVE
                                requestPickerAccess()
                            }
                            Spacer(Modifier.height(10.dp))
                            TextButton(onClick={page=Page.QUEUE}){Text("Transfer queue")}
                            TextButton(onClick={page=Page.FOLDER}) {
                                ShareIcon(R.drawable.share_folder, size=20)
                                Text("Share a folder with desktop", Modifier.padding(start=8.dp))
                            }
                            PersonalHome { page=personalPage(it) }
                            if(live.id.isNotEmpty())TextButton(onClick={page=Page.LOCATION}){Text("Live location · "+live.seconds/60+"m remaining")}
                            Spacer(Modifier.height(12.dp))
                        }
                        Page.QUEUE -> TransferQueuePage(a,prefs){page=Page.POLICIES}
                        Page.POLICIES -> TransferPoliciesPage(a,prefs){page=Page.QUEUE}
                        Page.FOLDER -> DesktopFolderPage(a, prefs)
                        Page.LOCATION,Page.CONTACT,Page.CLIPBOARD -> PersonalPage(a,requireNotNull(mode))
                        Page.PICK -> PickFiles(a,ui) {
                            page=Page.NEARBY
                            requestPickerAccess()
                        }
                        Page.RECEIVE, Page.NEARBY -> {
                            val sending=page==Page.NEARBY
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally) {
                                if(!sending){Spacer(Modifier.height(18.dp));Radar(Modifier.width(168.dp))}
                                Text(if(sending) "Choose a receiver" else if(fileNearby) "Ready to receive" else "Allow nearby access",Modifier.padding(top=16.dp),
                                    fontSize=23.sp,fontWeight=FontWeight.SemiBold)
                                Text(if(enhancedAvailable) (if(sending)"Choose the desktop or a phone connected through it." else "Choose this phone on the sending device, then accept the files here.")
                                    else if(sending)"Choose a nearby saved device or tap phones with NFC."
                                    else if(fileNearby) "Choose this phone on a saved device, or tap phones with NFC." else "Allow nearby Wi-Fi to receive files from another device.",
                                    Modifier.padding(horizontal=14.dp,vertical=10.dp),textAlign=TextAlign.Center,color=ShareMuted)
                                if(!fileNearby)ShareButton("Allow nearby access",R.drawable.share_devices,click=::requestPickerAccess)
                                else if(prefs.hasSharePeers && !share.fileAccess && (prefs.bluetoothDiscovery!=BluetoothDiscovery.OFF || prefs.phoneFileTransport!=PhoneFileTransport.DIRECT))
                                    ShareButton("Allow Bluetooth phone transfers",R.drawable.share_devices,primary=false) { a.requestFileAccess(false) }
                                if(!sending && prefs.enhancedFiles) {
                                    val offer=inbox?.offer
                                    if(offer!=null) {
                                        val count=offer.files.size
                                        Text(offer.name+" wants to send "+count+if(count==1)" file" else " files")
                                        ShareButton("Accept files",R.drawable.share_receive){share.receiveEnhanced(offer)}
                                        val scope=rememberCoroutineScope()
                                        TextButton(onClick={scope.launch{runCatching{hub.endpoint(prefs).post("cancel",obj("id" to offer.id));hub.poll(prefs)}}}){Text("Decline")}
                                    } else Text(hubStatus.ifBlank{"Waiting for the paired desktop"},color=ShareMuted)
                                }
                                if(sending) {
                                    Spacer(Modifier.height(15.dp))
                                    Panel {
                                        if(prefs.enhancedFiles){
                                            val pc=prefs.filePeer
                                            ItemLine(R.drawable.share_laptop,pc?.name ?: "Paired desktop",hubStatus,
                                                if(inbox!=null && pc!=null)({share.sendEnhanced("desktop",pc.name)}) else null)
                                            inbox?.phones?.forEach{phone->ItemLine(R.drawable.share_phone,phone.name,"Via "+(pc?.name ?: "desktop"),
                                                {share.sendEnhanced(phone.id,phone.name)})}
                                        }
                                        if(!prefs.enhancedFiles && link.authenticated)ItemLine(R.drawable.share_laptop, app.link.desktop?.shareName?.ifBlank { link.peer } ?: link.peer,
                                            if ("pc/" + app.link.peerId in bluetooth) "Nearby · Bluetooth · Wi-Fi Direct connected" else "Paired desktop",
                                            if(nearby) share::sendDesktop else null)
                                        if(!prefs.enhancedFiles)prefs.peers.filter { !link.authenticated || app.link.peerId != it.id }.forEach { pc ->
                                            ItemLine(R.drawable.share_laptop,pc.name,if (pc.discoveryId in bluetooth) "Nearby · Bluetooth" else "Saved desktop · Connect over Wi-Fi Direct",
                                                if(nearby) ({share.sendToDesktop(pc)}) else null)
                                        }
                                        prefs.shareContacts.filter { it.key in online || bluetoothCandidates }.forEach { contact ->
                                            ItemLine(R.drawable.share_phone,contact.name,if(contact.key in bluetooth)"Nearby · Bluetooth" else if(contact.key in online)"Nearby" else "Saved phone · tap to check",
                                                if(nearby || share.bluetoothReachable(contact.key) || bluetoothCandidates) ({share.sendSaved(contact)}) else null)
                                        }
                                    }
                                    if(!link.authenticated && online.isEmpty() && !bluetoothCandidates)Text("Looking for saved devices…",Modifier.padding(18.dp),color=ShareMuted)
                                    TextButton(onClick={page=Page.QUEUE}){Text("Schedule selected files")}
                                    if(ui.retryNfc)TextButton(onClick=share::retryNfc){Text("Try NFC again")}
                                }
                                if((sending || inbox?.offer==null) && ui.status.isNotBlank() && !ui.busy && ui.status!="Ready to share")Text(ui.status,Modifier.padding(10.dp),color=ShareMuted)
                                if(ui.connectingDesktop)TextButton(onClick=share::cancelDesktopWait){Text("Cancel")}
                                Spacer(Modifier.height(16.dp))
                            }
                        }
                        Page.TRANSFER -> {
                            val record=current?.takeIf { detail.isEmpty() || it.id==detail } ?: history.firstOrNull { it.id==detail }
                            if(record!=null)TransferView(a,record,share::cancel,
                                retry={detail="";if(share.retrySelection(record.files,record)){page=Page.NEARBY;requestPickerAccess()}else{page=Page.PICK;a.pick()}},
                                more={share.clear();detail="";page=Page.PICK;a.pick()},done={detail="";page=Page.HOME},
                                diagnostics={detail=record.id;diagnosticsFromTransfer=true;page=Page.DIAGNOSTICS})
                            else Text("No transfer in progress.",color=ShareMuted)
                        }
                        Page.DIAGNOSTICS -> {
                            val record = if(diagnosticsFromTransfer) current?.takeIf { it.id==detail } ?: history.firstOrNull { it.id==detail }
                                else current?.takeIf { active!=null || it.id==detail }
                            LaunchedEffect(active?.id) { if(!diagnosticsFromTransfer && active!=null)detail=active.id }
                            DiagnosticsPage(app, record, link, a.resumed)
                        }
                        Page.HISTORY -> {
                            Row {
                                TextButton(onClick={page=Page.QUEUE}){Text("Transfer queue")}
                                TextButton(onClick={detail=active?.id.orEmpty();diagnosticsFromTransfer=false;page=Page.DIAGNOSTICS}){Text("Diagnostics")}
                            }
                            ShareHistory(a,active,history){ id->detail=id;page=Page.TRANSFER }
                        }
                        Page.DEVICES -> ShareDevices(a,prefs,link,online)
                        Page.SETTINGS -> SharePreferences(a,prefs){page=Page.POLICIES}
                    }
                    }
                }
                if(page in roots) {
                    HorizontalDivider(color=ShareEdge,thickness=.5.dp)
                    NavigationBar(containerColor=Color(0xff10171e),windowInsets=WindowInsets(0,0,0,0)) {
                        roots.forEach { target -> NavigationBarItem(selected=target==page,onClick={page=target},
                            icon={ShareIcon(topIcon(target),size=22)},label={Text(if(target==Page.HOME)"Home" else target.title)},
                            colors=NavigationBarItemDefaults.colors(indicatorColor=ShareSelected,selectedIconColor=ShareInk,
                                selectedTextColor=ShareAccent,unselectedIconColor=ShareMuted,unselectedTextColor=ShareMuted)) }
                    }
                }
            }
        }
        if(personalApproval.isNotEmpty()) AlertDialog(onDismissRequest={app.personal.respond(false)},text={Text(personalApproval)},confirmButton={TextButton(onClick={app.personal.respond(true)}){Text("Accept")}},dismissButton={TextButton(onClick={app.personal.respond(false)}){Text("Decline")}})
        if(loaded)SharingPrompts(app,prefs)
        a.invitation?.let { invite -> AlertDialog(onDismissRequest={a.invitation=null},title={Text("Pair with "+invite.peer.name+"?")},
            text={Text("Allow this desktop to send and receive files over Wi-Fi Direct.")},
            confirmButton={TextButton(onClick={if(nearby){app.pair(invite);a.invitation=null;page=Page.DEVICES}else a.requestNearby()}){Text(if(nearby)"Pair" else "Allow nearby Wi-Fi")}},
            dismissButton={TextButton(onClick={a.invitation=null}){Text("Cancel")}}) }
        if(notice.isNotEmpty())AlertDialog(onDismissRequest={app.notice.value=""},text={Text(notice)},confirmButton={TextButton(onClick={app.notice.value=""}){Text("OK")}})
    }
}
@Composable private fun ColumnScope.PickFiles(a:ShareExperienceActivity,ui:ShareView,next:()->Unit) {
    val categories=listOf("All","Photos","Videos","Files")
    var category by rememberSaveable { mutableStateOf("All") }
    val icons=listOf(R.drawable.share_folder,R.drawable.share_image,R.drawable.share_video,R.drawable.share_document)
    var selected by remember(ui.sequence,ui.files) { mutableStateOf(ui.files.indices.toSet()) }
    val mime=when(category){"Photos"->"image/*";"Videos"->"video/*";else->"*/*"}
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        categories.forEachIndexed { index,c ->
            Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(if(c==category)ShareBlue else SharePanel)
                .clickable { category=c }.padding(vertical=9.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                val color=if(c==category)ShareInk else ShareMuted
                ShareIcon(icons[index],size=18,color=color); Text(c,fontSize=12.sp,color=color)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top=14.dp), verticalAlignment=Alignment.CenterVertically) {
        Text("Selection",Modifier.weight(1f),fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        TextButton(onClick={a.pick(mime)}){Text(if(ui.files.isEmpty())"Choose files" else "Change files")}
    }
    val visible=remember(category,ui.files){ui.files.withIndex().filter { (_,f)->when(category) {
        "Photos"->f.mime.startsWith("image/");"Videos"->f.mime.startsWith("video/");"Files"->!f.mime.startsWith("image/")&&!f.mime.startsWith("video/");else->true } }}
    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
        if(ui.preparing) item { Column { LinearProgressIndicator(Modifier.fillMaxWidth());Text("Preparing files…",Modifier.padding(vertical=10.dp),color=ShareMuted) } }
        if(visible.isEmpty() && !ui.preparing) item { Text(if(ui.files.isEmpty())"Choose files from your phone." else "No files in this category.",
            Modifier.padding(vertical=12.dp),color=ShareMuted) }
        items(visible,key={it.index}) { (index,file) ->
            val toggle={selected=if(index in selected)selected-index else selected+index}
            ItemLine(mimeIcon(file.mime),file.name,Formatter.formatShortFileSize(a,file.size),toggle) {
                Checkbox(checked=index in selected,onCheckedChange=null)
            }
        }
        if(ui.status.startsWith("Could not"))item { Text(ui.status,color=ShareMuted) }
    }
    val size=Formatter.formatShortFileSize(a,ui.files.filterIndexed { i,_->i in selected }.sumOf { it.size })
    ShareButton("Send ("+selected.size+")  ·  "+size,R.drawable.share_send,enabled=selected.isNotEmpty() && !ui.preparing) {
        a.app.sharing.keepSelected(selected); next()
    }
    Spacer(Modifier.height(16.dp))
}


@Composable private fun DesktopFolderPage(a: ShareExperienceActivity, prefs: Prefs) {
    val grant by a.app.desktopFolder.grant.collectAsState()
    var selected by rememberSaveable { mutableStateOf("") }
    val pc = prefs.peers.find { it.id == selected } ?: prefs.peer ?: prefs.peers.firstOrNull()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical=12.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        grant?.let { g ->
            Panel {
                Column(Modifier.padding(horizontal=14.dp, vertical=10.dp), verticalArrangement=Arrangement.spacedBy(5.dp)) {
                    Text(g.name, fontWeight=FontWeight.Bold)
                    val desktop = prefs.peers.find { it.id == g.peer }?.name ?: "Paired desktop"
                    Text(desktop + if (g.edit) " can read and edit this folder." else " can read this folder.", color=ShareMuted)
                    TextButton(onClick=a.app.desktopFolder::stop) { Text("Stop sharing folder") }
                }
            }
        }
        if (pc == null) Text("Pair a desktop over Wi-Fi Direct to share a folder.", color=ShareMuted)
        else {
            if (prefs.peers.size > 1) prefs.peers.forEach { peer ->
                TextButton(onClick={selected=peer.id}) { Text((if (peer == pc) "✓ " else "") + peer.name) }
            }
            val recordAccess=prefs.recordBackupPeers[pc.id]==pc.pin
            Text("Versioned backups",fontWeight=FontWeight.Bold)
            Text("Allow this desktop to back up selected PhoneBridge records, including pinned clips, call notes and SMS drafts.",color=ShareMuted)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Back up PhoneBridge records",Modifier.weight(1f)); Switch(recordAccess,{enabled->
                    a.app.set { p->p.copy(recordBackupPeers=if(enabled)p.recordBackupPeers+(pc.id to pc.pin) else p.recordBackupPeers-pc.id,
                        recordRestorePeers=if(enabled)p.recordRestorePeers else p.recordRestorePeers-pc.id) }
                })
            }
            if(recordAccess) Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Allow record restoration",Modifier.weight(1f)); Switch(prefs.recordRestorePeers[pc.id]==pc.pin,{enabled->
                    a.app.set { p->p.copy(recordRestorePeers=if(enabled)p.recordRestorePeers+(pc.id to pc.pin) else p.recordRestorePeers-pc.id) }
                })
            }
            Text("Choose the Android folder " + pc.name + " can open over Wi-Fi Direct.", color=ShareMuted)
            ShareButton("Choose read-only folder", R.drawable.share_folder) { a.chooseDesktopFolder(pc, false) }
            ShareButton("Choose folder for editing", R.drawable.share_document, primary=false) { a.chooseDesktopFolder(pc, true) }
        }
    }
}
