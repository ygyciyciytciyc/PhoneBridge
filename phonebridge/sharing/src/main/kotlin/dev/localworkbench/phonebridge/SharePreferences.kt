package dev.localworkbench.phonebridge

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import dev.localworkbench.sharing.R

@Composable internal fun SharePreferences(a: ShareExperienceActivity, prefs: Prefs, openPolicies:()->Unit) {
    val app=a.app; val s=app.sharing
    val state by s.ui.collectAsState()
    val pending by app.transferApproval.pending.collectAsState()
    var edit by rememberSaveable { mutableStateOf(false) }
    var editLimit by rememberSaveable { mutableStateOf(false) }
    var limitText by rememberSaveable { mutableStateOf("") }
    var name by remember(prefs.shareName) { mutableStateOf(prefs.shareName) }
    val available=app.transferApproval.available()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)) {
        Panel { ItemLine(R.drawable.share_phone,prefs.shareName,"Device name", {edit=true}) }
        Panel { ItemLine(R.drawable.share_folder,"Files per transfer",prefs.fileLimit.toString()+" on this device", {
            limitText=prefs.fileLimit.toString();editLimit=true
        }) }
        Panel { ItemLine(R.drawable.share_transfers,"Transfer policies","Scheduling, battery, storage and network",openPolicies) }
        EnginePreferences(a,prefs,!state.busy && !state.preparing && pending==null)
        ReceiveSettings(a,prefs)
        FileInternetPreferences(app,prefs)
        Text("Background receiving",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        Panel {
            Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically) {
                Text("Receive from saved phones",Modifier.weight(1f))
                ShareSwitch(prefs.backgroundFiles,onCheckedChange={ wanted->
                    app.set { it.copy(backgroundFiles=wanted) }; if(wanted)a.requestFileAccess(true)
                })
            }
            Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically) {
                Text("Verify each background transfer",Modifier.weight(1f))
                ShareSwitch(prefs.verifyBackgroundFiles,onCheckedChange=s::setBackgroundVerification,
                    enabled=prefs.backgroundFiles && available && pending==null && !state.busy)
            }
        }
        Text("Saved phones can send while Share is closed. A notification shows progress and lets you cancel. If verification is on, tap the notification before any files are received.",color=ShareMuted)
        if(prefs.backgroundFiles && prefs.shareContacts.isEmpty())Text("Save a phone with an NFC tap to start background receiving.",color=ShareMuted)
        val missingBluetooth=!BluetoothFileRadio.permissions.all(app::hasPermission)
        if((prefs.backgroundFiles || prefs.phoneFileTransport!=PhoneFileTransport.DIRECT) && (missingBluetooth || (prefs.backgroundFiles && !BackgroundFileNotices.visible(app)))) {
            ShareButton("Allow background transfer access",R.drawable.share_devices,primary=false){a.requestFileAccess(prefs.backgroundFiles)}
            if(prefs.backgroundFiles && !BackgroundFileNotices.visible(app))Text("Allow notifications for background file transfers in Android settings.",color=ShareMuted)
        }
        Text("Phone-to-phone transport",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        Panel {
            Column(Modifier.selectableGroup()){
                PhoneFileTransport.entries.forEach { mode->
                    val selected=prefs.phoneFileTransport==mode
                    Row(Modifier.fillMaxWidth().selectable(selected,enabled=!state.busy,role=Role.RadioButton){
                        app.set{it.copy(phoneFileTransport=mode)};if(mode!=PhoneFileTransport.DIRECT)a.requestFileAccess(prefs.backgroundFiles)
                    }.padding(horizontal=14.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically){
                        RadioButton(selected,onClick=null);Text(mode.label,Modifier.padding(start=12.dp))
                    }
                }
            }
        }
        Text("Bluetooth is slower and leaves your Wi-Fi connected. Either phone can request it. Background means the receiving phone has left Share. Desktop transfers keep using Wi-Fi Direct.",color=ShareMuted)
        Text("Find saved devices with Bluetooth",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        Panel {
            Column(Modifier.selectableGroup()) {
                BluetoothDiscovery.entries.forEach { mode ->
                    val selected = prefs.bluetoothDiscovery == mode
                    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) {
                        app.set { it.copy(bluetoothDiscovery = mode) }
                        if (mode != BluetoothDiscovery.OFF) a.requestDiscovery(mode)
                    }.padding(horizontal=14.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(selected,onClick=null)
                        Text(mode.label, Modifier.padding(start=12.dp))
                    }
                }
            }
        }
        if (prefs.bluetoothDiscovery == BluetoothDiscovery.BACKGROUND)
            Text("An ongoing notification keeps this phone visible to saved devices. Enable background receiving separately to accept files.",color=ShareMuted)
        if (prefs.bluetoothDiscovery != BluetoothDiscovery.OFF && !s.bluetoothPermitted)
            ShareButton("Allow Bluetooth discovery",R.drawable.share_devices,primary=false) { a.requestDiscovery(prefs.bluetoothDiscovery) }
        Text("Transfer approval",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        Panel {
            for(sending in listOf(true,false)) {
                Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(if(sending)"Verify before sending" else "Verify before receiving",Modifier.weight(1f))
                    ShareSwitch(if(sending)prefs.verifySending else prefs.verifyReceiving,
                        onCheckedChange={s.setVerification(sending,it)},enabled=available && pending==null && !state.busy)
                }
            }
        }
        if(!available)Text("An enrolled strong biometric is required to approve protected transfers.",color=ShareMuted)
        if(prefs.hideSavePrompt || prefs.neverSave.isNotEmpty())TextButton(onClick={app.set { it.copy(hideSavePrompt=false,neverSave=emptySet()) }}){Text("Reset device save prompts")}
        if(!s.nearby())ShareButton("Allow nearby Wi-Fi",R.drawable.share_devices,click=a::requestNearby)
    }
    if(editLimit) {
        val limit=limitText.toIntOrNull()?.takeIf{it in 1..SHARE_MAX_FILES}
        AlertDialog(onDismissRequest={editLimit=false},title={Text("Files per transfer")},text={Column {
            Text("Applies to sending and receiving. Both devices must allow the selection. The combined size limit is 1 TiB.")
            OutlinedTextField(limitText,{if(it.length<=5 && it.all(Char::isDigit))limitText=it},
                label={Text("Maximum files (1–"+SHARE_MAX_FILES+")")},singleLine=true,isError=limit==null,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
        }},confirmButton={TextButton(enabled=limit!=null && !state.busy,onClick={limit?.let { n->app.set{it.copy(maxFiles=n)} };editLimit=false}){Text("Save")}},
            dismissButton={TextButton(onClick={editLimit=false}){Text("Cancel")}})
    }
    if(edit)AlertDialog(onDismissRequest={edit=false},title={Text("Device name")},
        text={OutlinedTextField(name,{name=it},singleLine=true,label={Text("Sharing name")})},
        confirmButton={TextButton(enabled=name.isNotBlank() && name.trim().toByteArray().size<=48,onClick={s.name(name);edit=false}){Text("Save")}},
        dismissButton={TextButton(onClick={edit=false}){Text("Cancel")}})
}
@Composable internal fun ShareDevices(a: ShareExperienceActivity, prefs: Prefs, link: Link, online: Set<String>) {
    val app=a.app
    val bluetooth by app.sharing.bluetoothNearby.collectAsState()
    var phoneQr by rememberSaveable { mutableStateOf(false) }
    var pairing by rememberSaveable { mutableStateOf(false) }
    var inviteText by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var forget by remember { mutableStateOf<ShareContact?>(null) }
    val radioDevices by app.link.wifi.peers.collectAsState()
    val radioStatus by app.link.wifi.message.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Surface(onClick={phoneQr=true},shape=tileShape,color=ShareSelected,contentColor=ShareInk){Row(Modifier.fillMaxWidth().heightIn(min=56.dp).padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){ShareIcon(R.drawable.share_qr);Text("Pair a phone with QR",Modifier.weight(1f).padding(start=16.dp),fontWeight=FontWeight.SemiBold);ShareIcon(R.drawable.share_chevron,size=17)}}
        if(link.authenticated || prefs.peers.isNotEmpty())Panel {
            prefs.peers.forEach { pc ->
                ItemLine(R.drawable.share_laptop,pc.name,when {
                    pc.discoveryId in bluetooth && link.authenticated && app.link.peerId==pc.id -> "Nearby · Bluetooth · Wi-Fi Direct connected"
                    pc.discoveryId in bluetooth -> "Nearby · Bluetooth"
                    link.authenticated && app.link.peerId==pc.id -> "Connected over Wi-Fi Direct"
                    else -> "Paired desktop"
                })
            }
        }
        if(prefs.shareContacts.isNotEmpty())Panel {
            prefs.shareContacts.forEach { c->ItemLine(R.drawable.share_phone,c.name,
                if(c.key in bluetooth)"Nearby · Bluetooth" else if(c.key in online)"Nearby" else "Saved device") { TextButton(onClick={forget=c}){Text("Forget")} } }
        } else Text("Pair using QR or tap phones during a transfer to save a nearby device.",color=ShareMuted)
        if (prefs.hasSharePeers && prefs.bluetoothDiscovery != BluetoothDiscovery.OFF && !app.sharing.bluetoothPermitted)
            ShareButton("Allow Bluetooth discovery",R.drawable.share_devices,primary=false) { a.requestDiscovery(prefs.bluetoothDiscovery) }
        if(!link.authenticated) {
            Panel { ItemLine(R.drawable.share_laptop,"Find nearby desktops",action={
                if(!app.sharing.nearby())a.requestNearby() else { scanning=true;app.link.wifi.discover() }
            }) }
            if(scanning) {
                if(radioStatus.isNotEmpty())Text(radioStatus,color=ShareMuted)
                Panel { radioDevices.forEach { device->ItemLine(R.drawable.share_laptop, device.deviceName.ifBlank { "Wi-Fi Direct device" },
                    "Connect over Wi-Fi Direct", {app.link.wifi.connect(device)}) } }
            }
            Panel { ItemLine(R.drawable.share_plus,"Use desktop invitation",action={pairing=true}) }
        }
    }
    if(phoneQr)PhoneQrDialog(app){phoneQr=false}
    if(pairing) AlertDialog(onDismissRequest={pairing=false},title={Text("Pair a desktop")},text={Column {
        Text("Paste the pairing link from the PhoneBridge desktop widget.")
        OutlinedTextField(inviteText,{inviteText=it;invalid=false},label={Text("Pairing link")},isError=invalid,
            supportingText=if(invalid)({Text("Enter a valid PhoneBridge invitation.")})else null)
    }},confirmButton={TextButton(onClick={runCatching { Invitation.parse(inviteText) }.onSuccess { a.invitation=it;pairing=false;inviteText="" }.onFailure { invalid=true }}){Text("Continue")}},
        dismissButton={TextButton(onClick={pairing=false;inviteText=""}){Text("Cancel")}})
    forget?.let { peer->AlertDialog(onDismissRequest={forget=null},title={Text("Forget "+peer.name+"?")},
        text={Text("Tap phones again to save this device.")},confirmButton={TextButton(onClick={app.sharing.forget(peer.key);forget=null}){Text("Forget")}},
        dismissButton={TextButton(onClick={forget=null}){Text("Cancel")}}) }
}
