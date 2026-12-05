package dev.localworkbench.phonebridge

import android.Manifest.permission.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

private val Ink=Color(0xff0a1014); private val Panel=Color(0xf01c2228)
private val Green=Color(0xff7be5b0); private val Aqua=Color(0xff81d7e9); private val Muted=Color(0xffa5afb8)
private val StrokeColor=Color(0xff343e46)
@Composable private fun Glyph(id:Int,size:Int=24,tint:Color=Muted,description:String?=null) {
    Icon(painterResource(id),description,Modifier.size(size.dp),tint=tint)
}
@Composable private fun Glass(modifier:Modifier=Modifier,content:@Composable ColumnScope.()->Unit) {
    Surface(modifier,shape=RoundedCornerShape(19.dp),color=Panel,border=BorderStroke(1.dp,StrokeColor)) { Column(content=content) }
}
@Composable private fun Wave(modifier:Modifier) {
    Canvas(modifier) {
        val w=size.width; val h=size.height
        drawRect(Brush.radialGradient(listOf(Color(0xff193440),Ink),center=Offset(w*.62f,h*.12f),radius=w*.79f))
        val wave=Path().apply { moveTo(-w*.1f,h*.81f); cubicTo(w*.03f,h*.43f,w*.21f,h*.39f,w*.53f,h*.28f)
            cubicTo(w*.86f,h*.17f,w*.95f,h*.12f,w*1.1f,-h*.14f) }
        val glint=Brush.linearGradient(listOf(Color.Transparent,Color(0xff3d6c77),Color(0xffa3e4f2),Color.Transparent),
            start=Offset(0f,h*.6f),end=Offset(w,h*.10f))
        for(i in 11 downTo 1) drawPath(wave,glint,alpha=.018f,style=Stroke(i*3.dp.toPx()))
        drawPath(wave,glint,alpha=.64f,style=Stroke(.62.dp.toPx()))
    }
}
@Composable fun PhoneBridgeDashboard(a:MainActivity) {
    val app=a.app
    val link by app.link.ui.collectAsState(); val p by app.prefs.collectAsState(); val route by app.route.collectAsState()
    val flags by app.flags.collectAsState(); val notice by app.notice.collectAsState(); val dev by app.device.collectAsState()
    var page by rememberSaveable { mutableStateOf("Home") }; var section by rememberSaveable { mutableStateOf("Calls") }
    val sharing by app.sharing.ui.collectAsState()
    LaunchedEffect(a.showScreenPage) { if (a.showScreenPage) { page="Remote control"; a.showScreenPage=false } }
    LaunchedEffect(page) { if (page=="File sharing") { page="Home"; a.openSharing() } }
    LaunchedEffect(sharing.busy) { if (sharing.busy && a.dashboardVisible && page=="Home") a.openSharing() }
    val mayShare=app.sharing.nearby()
    LaunchedEffect(a.dashboardVisible,page,p.shareName,p.shareContacts,sharing.files,sharing.preparing,sharing.busy,sharing.retryNfc,a.sharePermissionTick) {
        val visible=a.dashboardVisible
        val receive=page=="Home"
        if(visible && app.transferApproval.isResumed(a)) app.sharing.setVisible(true,receive)
        a.nfc.update(when { !visible || !mayShare || p.shareName.isBlank() || sharing.busy -> 0
            app.sharing.canTapReceive() -> 1
            else -> 0 })
    }
    if(a.invitation!=null) {
        val i=a.invitation!!
        AlertDialog(onDismissRequest=a::dismissInvite,title={Text("Trust this desktop?")},text={Text("Connect to ${i.peer.name} using the identity in your invitation. You can revoke access in Settings.")},
            confirmButton={TextButton(onClick={ if(!app.permissions.network) a.permissions("android.permission.ACCESS_LOCAL_NETWORK") else a.acceptInvite(i) }){Text("Trust desktop")}},
            dismissButton={TextButton(onClick=a::dismissInvite){Text("Cancel")}})
    }
    BackHandler(page!="Home") { page="Home" }
    val colors=darkColorScheme(primary=Green,onPrimary=Ink,surface=Panel,background=Ink,onBackground=Color.White,onSurface=Color.White)
    MaterialTheme(colorScheme=colors) {
        SharingPrompts(app,p)
        Surface(modifier=Modifier.fillMaxSize(),color=Ink,contentColor=Color.White) { Box(Modifier.fillMaxSize().background(Ink)) {
            Wave(Modifier.fillMaxSize())
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),contentAlignment=Alignment.TopCenter) {
                val hero=(maxHeight*.29f).coerceIn(170.dp,260.dp)
                if(page=="Home") Column(Modifier.widthIn(max=550.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal=20.dp),
                    verticalArrangement=Arrangement.spacedBy(13.dp)) {
                    Row(Modifier.fillMaxWidth().padding(top=3.dp),horizontalArrangement=Arrangement.End) {
                        IconButton(onClick={page="Settings"}) { Glyph(R.drawable.ic_settings,23,Muted,"Settings") } }
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                        Box(Modifier.size(59.dp).clip(RoundedCornerShape(21.dp)).background(Brush.linearGradient(listOf(Color(0xff303840),Color(0xff141e24)))),
                            contentAlignment=Alignment.Center){ Glyph(R.drawable.ic_device,36,Aqua) }
                        Column { Text("PhoneBridge",fontSize=28.sp,fontWeight=FontWeight.SemiBold,letterSpacing=(-.8).sp)
                            Text("Phone ↔ Desktop",color=Muted,fontSize=15.sp) }
                    }
                    Column(Modifier.fillMaxWidth().heightIn(min=hero).clickable { page=if(link.authenticated)"Connection" else "Pair desktop" },
                        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                        val hue=if(link.authenticated)Green else Aqua
                        Box(Modifier.size(115.dp).background(Brush.radialGradient(listOf(hue.copy(alpha=.28f),hue.copy(alpha=.07f),Color.Transparent)),CircleShape),
                            contentAlignment=Alignment.Center) {
                            Box(Modifier.size(87.dp).border(1.dp,hue.copy(alpha=.18f),CircleShape).background(hue.copy(alpha=.10f),CircleShape),contentAlignment=Alignment.Center){
                                Box(Modifier.size(61.dp).border(1.dp,hue.copy(alpha=.45f),CircleShape).background(Color(0xff132526),CircleShape),contentAlignment=Alignment.Center){
                                    Glyph(if(link.authenticated) R.drawable.ic_check else R.drawable.ic_link,31,hue)
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(if(link.authenticated)"Connected" else if(link.state=="Connecting")"Connecting" else "Not connected",
                            fontSize=30.sp,fontWeight=FontWeight.SemiBold,letterSpacing=(-.8).sp)
                        Text(if(link.authenticated) "${link.peer} · "+if(p.desktopMode)"Desktop Mode" else "Phone Mode" else "Pair your CachyOS desktop  ›",
                            color=if(link.authenticated)Muted else Aqua,fontSize=15.sp)
                    }
                    Glass(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(5.dp)) {
                            listOf("Calls" to R.drawable.ic_calls,"Messages" to R.drawable.ic_messages,"Voicemail" to R.drawable.ic_voicemail).forEach { (label,icon)->
                                val chosen=section==label
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(15.dp)).background(if(chosen) Color(0xff213b39) else Color.Transparent)
                                    .clickable { section=label;page=label }.padding(vertical=11.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                    Glyph(icon,22,if(chosen)Green else Muted); Spacer(Modifier.height(5.dp))
                                    Text(label,color=if(chosen)Color(0xffcff4e8) else Muted,fontSize=13.sp)
                                }
                            }
                        }
                    }
                    Glass(Modifier.fillMaxWidth()) { Row(Modifier.fillMaxWidth().padding(15.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(13.dp)) {
                        Glyph(R.drawable.ic_desktop); Column(Modifier.weight(1f)) { Text("Desktop Mode",fontWeight=FontWeight.Medium)
                            Text("Show calls and controls on your PC",fontSize=12.sp,color=Muted) }
                        Switch(p.desktopMode,{v->app.set { it.copy(desktopMode=v) }},modifier=Modifier.semantics { contentDescription="Desktop Mode" })
                    } }
                    Glass(Modifier.fillMaxWidth()) {
                        DetailRow(R.drawable.ic_link,"File sharing","Send or receive over direct Wi-Fi",false){a.openSharing()}
                        HorizontalDivider(color=StrokeColor,modifier=Modifier.padding(horizontal=18.dp))
                        DetailRow(R.drawable.ic_desktop,"Remote control","Share your screen with a paired PC",app.screenState.collectAsState().value.active){page="Remote control"}
                        HorizontalDivider(color=StrokeColor,modifier=Modifier.padding(horizontal=18.dp))
                        DetailRow(R.drawable.ic_wifi,"Direct Wi-Fi",if(link.authenticated) dev.s("wifiStandard").ifBlank { "Connected to PC" } else "Find a nearby desktop",link.authenticated){page="Direct Wi-Fi"}
                        HorizontalDivider(color=StrokeColor,modifier=Modifier.padding(horizontal=18.dp))
                        DetailRow(R.drawable.ic_audio,"Audio Routing",when { dev.b("audio")->"PC call audio active"; dev.b("hfp")->"PC hands-free connected"; else->"Phone audio" },dev.b("audio")){page="Audio Routing"}
                        HorizontalDivider(color=StrokeColor,modifier=Modifier.padding(horizontal=18.dp))
                        DetailRow(R.drawable.ic_shield,"Permissions",if(flags.b("localNetwork"))"Manage feature access" else "Set up feature access",flags.b("localNetwork")){page="Permissions"}
                    }; Spacer(Modifier.height(14.dp))
                } else Column(Modifier.widthIn(max=550.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement=Arrangement.spacedBy(13.dp)){
                    Row(verticalAlignment=Alignment.CenterVertically) { IconButton(onClick={page="Home"}) {Glyph(R.drawable.ic_back,22,Color.White,"Back")}
                        Text(page,fontSize=25.sp,fontWeight=FontWeight.SemiBold) }
                    Pages(a,page,p,link,flags,route) { page=it }
                    if(notice.isNotEmpty()) Text(notice,color=Aqua)
                }
            }
        }
    } }
}
@Composable private fun DetailRow(icon:Int,title:String,detail:String,ready:Boolean,open:()->Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick=open).padding(horizontal=16.dp,vertical=12.dp),
        horizontalArrangement=Arrangement.spacedBy(14.dp),verticalAlignment=Alignment.CenterVertically) {
        Glyph(icon,23); Column(Modifier.weight(1f)){Text(title,fontWeight=FontWeight.Medium);Text(detail,color=Muted,fontSize=13.sp)}
        Glyph(if(ready)R.drawable.ic_check else R.drawable.ic_chevron,16,if(ready)Green else Muted)
    }
}
@Composable private fun Feature(label:String,desc:String,on:Boolean,change:(Boolean)->Unit) {
    Glass(Modifier.fillMaxWidth()) { Row(Modifier.fillMaxWidth().padding(14.dp),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f)){Text(label,fontWeight=FontWeight.Medium);Text(desc,color=Muted,fontSize=13.sp)}
        Switch(on,change,modifier=Modifier.semantics { contentDescription=label })
    } }
}
@Composable private fun Action(label:String,click:()->Unit) {
    OutlinedButton(onClick=click,modifier=Modifier.fillMaxWidth().heightIn(min=46.dp)){Text(label)}
}
@Composable private fun Pages(a:MainActivity,page:String,p:Prefs,link:Link,f:JsonObject,route:Route,go:(String)->Unit) {
    val b=a.app
    fun access(key:String)=if(f.b(key))"Granted" else "Request access"
    when(page) {
        "Remote control" -> {
            val status by b.screenState.collectAsState()
            val accessService by b.screenInput.collectAsState()
            var audio by rememberSaveable { mutableStateOf(false) }
            var input by rememberSaveable { mutableStateOf(false) }
            Text(p.peer?.name ?: "Pair a desktop to share your screen", fontSize=20.sp)
            if (status.active) {
                Text(status.message, color=Muted)
                Action("Stop sharing") { b.screenService?.end("Screen sharing stopped.") }
            } else {
                Text("Open Remote control on your desktop, then approve screen sharing here. Locking this phone ends the session.", color=Muted)
                val audioGranted = b.hasPermission(RECORD_AUDIO)
                Feature("Playback audio", "Forward sound from apps that allow capture.", audio && audioGranted) { enabled ->
                    audio = enabled
                    if (enabled && !audioGranted) a.permissions(RECORD_AUDIO)
                }
                Feature("Remote input", "Allow this desktop to tap, swipe and type during this session.", input && accessService != null) { enabled ->
                    input = enabled
                    if (enabled && accessService == null) a.settings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                }
                val available = p.enabled && p.peer != null && b.link.wifi.route != null
                if (!available) {
                    val peer = p.peer
                    if (peer == null) Action("Pair desktop") { go("Pair desktop") }
                    else Action("Connect over Wi-Fi Direct") {
                        b.enable()
                        b.link.wifi.requestSavedDesktop(peer.id)
                        go("Direct Wi-Fi")
                    }
                }
                Button(enabled=available,onClick={ a.requestScreen(audio, input) }, modifier=Modifier.fillMaxWidth()) { Text("Share screen") }
                if (status.message.isNotBlank()) Text(status.message, color=Muted)
            }
        }
        "Settings"->{
            listOf("Connection","Calls","Data sync","Messages","Voicemail","File sharing","Remote control","Direct Wi-Fi","Audio Routing","Permissions").forEach { Action(it) {if(it=="File sharing")a.openSharing(true) else go(it)} }
        }
        "Pair desktop"->{
            var input by remember { mutableStateOf("") }; var error by remember { mutableStateOf("") }

            Action("Connect over Wi-Fi Direct"){go("Direct Wi-Fi")}
            Text("After connecting, scan the desktop pairing invitation or paste it here.",color=Muted)
            if(!f.b("localNetwork")) Action("Allow local network"){a.permissions("android.permission.ACCESS_LOCAL_NETWORK")}

            OutlinedTextField(input,{input=it},Modifier.fillMaxWidth(),label={Text("Desktop invitation")},singleLine=true,
                visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation())
            Action("Pair desktop"){runCatching { Invitation.parse(input) }.onSuccess {
                if(b.permissions.network){b.pair(it);input="";go("Home")} else error="Allow local network access first." }.onFailure {error="Enter a complete PhoneBridge invitation."}}
            if(error.isNotBlank()) Text(error,color=Color(0xffffb1a3))
        }
        "Connection"->{
            Text(link.state+link.latency?.let{" · $it ms"}.orEmpty(),fontSize=20.sp)
            if(link.error.isNotEmpty()) Text(link.error,color=Muted)
            p.peers.forEach { peer->
                Glass(Modifier.fillMaxWidth()){Text(peer.name,Modifier.padding(14.dp),fontWeight=FontWeight.SemiBold)
                    Text("Key · "+peer.pin.chunked(6).joinToString(" "),Modifier.padding(horizontal=14.dp),fontSize=12.sp,color=Muted)
                    TextButton(onClick={ b.selectPeer(peer.id) }){Text("Connect")}
                    TextButton(onClick={b.link.revoke(peer.id)}){Text("Revoke trust")} }
            }
            Action("Pair a desktop"){go("Pair desktop")}
            if(p.enabled) Action("Disconnect"){b.disable()} else if(p.peer!=null) Action("Reconnect"){b.enable()}
        }
        "Calls"->{
            val native by b.localDialer.ready.collectAsState()
            val usesPhone = a.getSystemService(android.telecom.TelecomManager::class.java).defaultDialerPackage == dev.localworkbench.telecomipc.CallWire.PHONE
            if (usesPhone) Text(if(native)"PhoneBridge Phone · Connected" else "PhoneBridge Phone · On this device",fontWeight=FontWeight.Medium)
            Feature("Cellular calls",if(usesPhone)"Use your default phone app for desktop call controls" else "Screening and call-state updates",p.calls){v->
                b.set{it.copy(calls=v)};if(v && !usesPhone)a.permissions(READ_PHONE_STATE)}
            if(!usesPhone){
            Action("Call screening · "+access("screening")){a.screenRole()}
            Action("Outgoing calls · "+access("dial")){a.permissions(CALL_PHONE)}
            Feature("Phone answering fallback","Use Samsung Phone for an identified incoming call",p.telecomFallback){v->
                b.set { it.copy(telecomFallback=v) };if(v)a.permissions(ANSWER_PHONE_CALLS,READ_PHONE_STATE)}
            }
            var priority by remember(p.priority){mutableStateOf(p.priority.joinToString(", "))}
            OutlinedTextField(priority,{priority=it},label={Text("Always ring these numbers")},modifier=Modifier.fillMaxWidth())
            Action("Save priority numbers"){b.set{it.copy(priority=priority.split(',').map(String::trim).filter(String::isNotBlank).toSet())}}
            Feature("WhatsApp and Signal","Use the call actions each provider exposes",p.voip){v->b.set{it.copy(voip=v)}}
            Feature("Accessibility call controls","Only supported call buttons on an unlocked phone",p.accessibility){v->b.set{it.copy(accessibility=v)}}
            if(p.accessibility) Action("Open Accessibility settings"){a.settings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)}
            Feature("Carrier video","Use the video controls your phone and carrier provide",p.carrierVideo){v->b.set{it.copy(carrierVideo=v)}}
            val sessions by b.calls.live.collectAsState()
            Text(if(sessions.isEmpty())"No active calls" else sessions.values.joinToString("\n"){(it.contactName?:it.number?:"Unknown caller")+" · "+it.state.name},color=Muted)
            val preview by b.localDialer.preview.collectAsState()
            if(native && p.carrierVideo) sessions.values.filter { it.provider=="cellular" && it.videoState=="video" && it.state==Phase.ACTIVE && !b.calls.protected(it.id) }.forEach { call ->
                Action(if(preview==call.id)"Return incoming video to phone" else "Show incoming video on CachyOS") {
                    b.localDialer.setPreview(if(preview==call.id)null else call.id)
                }
            }
            if(!usesPhone && p.carrierVideo && b.permissions.inCall && a.dashboardVisible)
                sessions.values.firstOrNull { it.videoState=="video" && b.telecom[it.id]?.videoCall!=null }?.let { CarrierVideoPanel(a,it.id) }
        }
        "Data sync"->{
            Feature("Contacts","Names, phone numbers, favorites and contact photos",p.contacts){v->b.set{it.copy(contacts=v)};if(v)a.permissions(READ_CONTACTS)}
            if (p.contacts) Feature("Allow desktop contact editing","Let the paired desktop edit names and numbers",p.desktopContactEdits && b.permissions.has(WRITE_CONTACTS)){ v ->
                b.set { it.copy(desktopContactEdits=v) }; if (v) a.permissions(WRITE_CONTACTS)
            }
            Feature("Call history","Use observed calls when Android history is restricted",p.history){v->b.set{it.copy(history=v)}}
            Feature("Ringtones","Export accessible phone ringtones to this desktop",p.ringtones){v->b.set{it.copy(ringtones=v)}}
            if(p.history) Action("Request Android call history"){a.permissions(READ_CALL_LOG)}
            Action("Sync enabled data now"){listOf("contacts","history","ringtone").forEach {b.sync.request(it,true)}}
        }
        "Messages"->{
            Feature("Desktop SMS drafts","Review new desktop messages in PhoneBridge Phone before sending",p.desktopSmsDrafts) { value ->
                b.set { it.copy(desktopSmsDrafts=value) }; if (value) a.permissions(POST_NOTIFICATIONS)
            }
            Feature("Notification sync","Share notifications from selected apps",p.notifications){v->b.set{it.copy(notifications=v)}}
            var input by remember(p.notificationApps){mutableStateOf(p.notificationApps.sorted().joinToString(", "))}
            OutlinedTextField(input,{input=it},label={Text("Allowed app package names")},modifier=Modifier.fillMaxWidth())
            Action("Save app filter"){b.set{it.copy(notificationApps=input.split(',').map(String::trim).filter { name->name.matches(Regex("[A-Za-z0-9_]+([.][A-Za-z0-9_]+)+")) }.toSet())}}
            Action("Notification listener · "+access("notificationListener")){a.settings(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)}
        }
        "Voicemail"->{Text("Manage greetings and listen to saved messages on CachyOS. Android routes live cellular audio to the selected call endpoint.",color=Muted)
            Action("View audio routing"){go("Audio Routing")} }
        "Direct Wi-Fi"->{
            val radios by b.link.wifi.peers.collectAsState()
            val status by b.link.wifi.message.collectAsState()
            Text(if(link.authenticated) "Connected to "+link.peer else "Wi-Fi Direct devices",fontSize=22.sp)
            if(b.link.wifi.route!=null) Text("Wi-Fi Direct · "+b.link.wifi.frequency+" MHz",color=Muted)
            if(status.isNotEmpty()) Text(status,color=Muted)
            Text("Choose this phone in the desktop widget, then select that desktop here.",color=Muted)
            Action("Find nearby desktops"){
                if(b.permissions.has(NEARBY_WIFI_DEVICES)) b.link.wifi.discover() else a.permissions(NEARBY_WIFI_DEVICES)
            }
            if (b.link.wifi.route == null) radios.forEach { device ->
                Action(device.deviceName.ifBlank { device.deviceAddress }) { b.link.wifi.connect(device) }
            }
        }
        "Audio Routing"->{
            val device by b.device.collectAsState()
            Text(when { device.b("audio")->"PC call audio active"; device.b("hfp")->"PC hands-free connected"; else->"Phone audio" },fontSize=22.sp)
            Text("SIM calls can use the PC microphone and headphones over Bluetooth. Wi-Fi Direct carries call controls, notifications, contacts and files.",color=Muted)
            if (!device.b("hfp")) Text("Pair the PC for Calls in Bluetooth settings, then choose this phone for voice in the desktop connection panel.",color=Muted)
            Action("Direct Wi-Fi"){go("Direct Wi-Fi")} }
        "Permissions"->{
            Action("Local network · "+access("localNetwork")){if(android.os.Build.VERSION.SDK_INT>=37)a.permissions("android.permission.ACCESS_LOCAL_NETWORK")}
            Action("Service notification · "+access("visibleNotification")){a.permissions(POST_NOTIFICATIONS)}
            Action("Direct Wi-Fi"){go("Direct Wi-Fi")};Action("Call access"){go("Calls")};Action("Contact and history access"){go("Data sync")}
            Action("Notification access"){go("Messages")}
        }
    }
}
