package dev.localworkbench.phonebridge

import android.content.*
import android.net.Uri
import android.provider.ContactsContract
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import dev.localworkbench.sharing.R
import kotlinx.coroutines.launch

internal fun PersonalMode.icon()=when(setting) { PersonalMode.LOCATION->R.drawable.share_pin;PersonalMode.CONTACT->R.drawable.share_card;else->R.drawable.share_clip }
@Composable internal fun PersonalHome(open:(PersonalMode)->Unit) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf(PersonalMode.LOCATION,PersonalMode.CONTACT,PersonalMode.CLIP).forEach { mode ->
            Surface(onClick={open(mode)},modifier=Modifier.weight(1f),shape=androidx.compose.foundation.shape.RoundedCornerShape(15.dp),color=SharePanel,border=BorderStroke(.7.dp,ShareEdge)) {
                Column(Modifier.padding(vertical=12.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    ShareIcon(mode.icon(),size=22);Spacer(Modifier.height(5.dp));Text(when(mode){PersonalMode.LOCATION->"Location";PersonalMode.CONTACT->"Contact card";else->"Clipboard"},fontSize=12.sp)
                }
            }
        }
    }
}
@Composable private fun OptionRow(label:String,value:Boolean,icon:Int,subtitle:String="",change:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value=value,role=Role.Switch,onValueChange=change).heightIn(min=48.dp).padding(horizontal=14.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically) {
        ShareIcon(icon,size=22);Spacer(Modifier.width(13.dp));Column(Modifier.weight(1f).padding(vertical=4.dp)) {
            Text(label,style=MaterialTheme.typography.titleSmall)
            if(subtitle.isNotBlank())Text(subtitle,color=ShareMuted,fontSize=12.sp,lineHeight=16.sp)
        };ShareSwitch(value,onCheckedChange=null)
    }
}
@Composable internal fun PersonalPage(a:ShareExperienceActivity,mode:PersonalMode) {
    val app=a.app;val s=app.personal;val p by app.prefs.collectAsState();val prefs=p.personal
    val current by s.armed.collectAsState();val busy by s.busy.collectAsState();val msg by s.message.collectAsState()
    val geo by s.location.view.collectAsState();val pin by s.pin.collectAsState();val invitation by s.incomingLink.collectAsState()
    val link by app.link.ui.collectAsState();val online by app.sharing.reachable.collectAsState();val clipTarget by s.clip.target.collectAsState()
    val scope=rememberCoroutineScope()
    var unlocked by remember(mode,prefs.locked(mode),a.resumed) { mutableStateOf(false) }
    var duration by rememberSaveable { mutableStateOf(s.minutes.toString()) }
    fun shareText(text:String) { a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text),"Send private connection details")) }
    fun viewMap(value:String) { if(MapPin.valid(value))runCatching { a.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(value))) }.onFailure {s.message.value="Install a map app to open this place"} }
    fun outgoing(type:PersonalMode) {
        if(!app.sharing.nearby())a.requestNearby()
        s.arm(type)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Panel { OptionRow("Enable "+mode.title.lowercase(),prefs.enabled(mode),mode.icon(),if(mode==PersonalMode.CLIP) "Share text, images, formatting and copied files." else "") { s.setting(mode,it,false) }
            HorizontalDivider(Modifier.padding(horizontal=14.dp),thickness=.5.dp,color=ShareEdge)
            OptionRow("Require biometrics",prefs.locked(mode),R.drawable.share_finger) { s.setting(mode,it,true) } }
        if(!prefs.enabled(mode)) {
            Text(when(mode){PersonalMode.LOCATION->"Enable location sharing to send a map pin or share your position for a time you choose."
                PersonalMode.CONTACT->"Choose what goes on your card. Both phones must open contact exchange before tapping."
                else->"Send copied content to a saved device and keep a searchable history."},color=ShareMuted)
        } else if(prefs.locked(mode) && !unlocked) {
            ShareButton("Unlock "+mode.title.lowercase(),mode.icon()) { scope.launch {
                unlocked=app.transferApproval.verify("Unlock "+mode.title.lowercase(),"View sharing settings and saved details","personal-view/"+mode.name+"/"+java.util.UUID.randomUUID())
            } }
            if(mode==PersonalMode.LOCATION && geo.id.isNotEmpty())
                ShareButton("Stop location now",R.drawable.share_cross,false){s.endLocation()}
            if(mode==PersonalMode.CLIP && clipTarget.isNotEmpty())
                ShareButton("Stop clipboard sync",R.drawable.share_cross,false){s.cancelExchange();s.clip.disableAuto()}
        } else when(mode) {
            PersonalMode.LOCATION->{
                if(geo.id.isNotEmpty()) {
                    Panel { ItemLine(R.drawable.share_pin,geo.peer.ifBlank { "Live location" },geo.status+" · "+geo.seconds/60+"m "+geo.seconds%60+"s remaining") }
                    geo.fix?.let { fix ->
                        Text("%.5f, %.5f".format(java.util.Locale.ROOT,fix.lat,fix.lon));Text("Accuracy about "+fix.accuracy+" m",color=ShareMuted)
                        ShareButton("Open current position in Maps",R.drawable.share_pin){viewMap("geo:"+fix.lat+","+fix.lon+"?q="+fix.lat+","+fix.lon)}
                    }
                    if(geo.invitation.isNotEmpty())ShareButton(if(geo.sending)"Send private invitation" else "Send connection reply",R.drawable.share_send){shareText(geo.invitation)}
                    ShareButton(if(geo.pinOnly)"Cancel pin transfer" else if(geo.sending)"Stop sharing now" else "Stop viewing",R.drawable.share_cross,false){s.endLocation()}
                } else {
                    if(geo.status.isNotBlank())Text(geo.status,color=ShareMuted)
                    OutlinedTextField(duration,{ if(it.length<=4 && it.all(Char::isDigit))duration=it },Modifier.fillMaxWidth(),label={Text("Duration in minutes (1–1440)")},
                        singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
                    if(!s.location.permitted())ShareButton("Allow phone location",R.drawable.share_pin,false){a.requestLocation()}
                    ShareButton("Share live location",R.drawable.share_pin,enabled=duration.toIntOrNull()?.let(PersonalLimits::minutes)==true && !busy) {
                        s.minutes=duration.toInt(); if(!s.location.permitted())a.requestLocation() else outgoing(PersonalMode.LOCATION)
                    }
                    Text("Locations travel directly between the phones. Google and Cloudflare STUN help them find a direct route. Some networks block direct connections.",color=ShareMuted,fontSize=13.sp)
                }
                if(invitation.isNotEmpty())ShareButton("Open private connection details",R.drawable.share_link,enabled=!busy){s.openRemote()}
                if(pin.isNotEmpty())Panel {
                    ItemLine(R.drawable.share_pin,"Map pin to send",pin)
                    TextButton(onClick={outgoing(PersonalMode.PIN)},enabled=!busy){Text("Choose pin recipient")}
                }
                if(prefs.lastPin.isNotEmpty())Panel { ItemLine(R.drawable.share_pin,"Received map pin",prefs.lastPin,{viewMap(prefs.lastPin)})
                    TextButton(onClick={app.set { it.copy(personal=it.personal.copy(lastPin="")) }}){Text("Clear pin")} }
            }
            PersonalMode.CONTACT->{
                var card by remember(prefs.card) { mutableStateOf(prefs.card) }
                OutlinedTextField(card.name,{card=card.copy(name=it.take(100))},Modifier.fillMaxWidth(),label={Text("Name")},singleLine=true)
                OutlinedTextField(card.phone,{card=card.copy(phone=it.take(80))},Modifier.fillMaxWidth(),label={Text("Phone number")},singleLine=true)
                OutlinedTextField(card.email,{card=card.copy(email=it.take(200))},Modifier.fillMaxWidth(),label={Text("Email")},singleLine=true)
                OutlinedTextField(card.note,{card=card.copy(note=it.take(500))},Modifier.fillMaxWidth(),label={Text("Other information")},maxLines=3)
                ShareButton("Save my card",R.drawable.share_check,false,enabled=card!=prefs.card && !busy){app.set {it.copy(personal=it.personal.copy(card=card))}}
                ShareButton("Ready to exchange cards",R.drawable.share_card,enabled=prefs.card.valid() && !busy && current!=PersonalMode.CONTACT){outgoing(mode)}
                prefs.lastCard?.let { c -> Panel {
                    ItemLine(R.drawable.share_card,c.name.ifBlank { "Received contact" },listOf(c.phone,c.email,c.note).filter(String::isNotBlank).joinToString("\n"))
                    TextButton(onClick={
                        val create=Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
                            .putExtra(ContactsContract.Intents.Insert.NAME,c.name).putExtra(ContactsContract.Intents.Insert.PHONE,c.phone)
                            .putExtra(ContactsContract.Intents.Insert.EMAIL,c.email).putExtra(ContactsContract.Intents.Insert.NOTES,c.note)
                        runCatching { a.startActivity(create) }.onFailure { s.message.value="A contacts editor is unavailable" }
                    }){Text("Save to contacts")}
                    TextButton(onClick={app.set {it.copy(personal=it.personal.copy(lastCard=null))}}){Text("Clear received card")}
                } }
            }
            else -> {
                Row(Modifier.padding(vertical=7.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) { ShareIcon(R.drawable.share_info,size=19,color=ShareMuted);Text("Choose a saved device for sync. Copies marked sensitive are skipped.",color=ShareMuted,fontSize=14.sp,lineHeight=19.sp) }
                ClipboardTools(a,p)
                ShareButton("Send latest clipboard",R.drawable.share_clip,enabled=!busy){outgoing(PersonalMode.CLIP)}
                if(clipTarget.isEmpty())ShareButton("Start two-way auto-sync",R.drawable.share_link,false,enabled=!busy){outgoing(PersonalMode.SYNC)}
                if(clipTarget.isNotEmpty() || prefs.clipboardPC.isNotEmpty()) {
                    val name=p.peers.find {it.id==clipTarget || (clipTarget.isEmpty() && it.id==prefs.clipboardPC)}?.name ?: p.shareContacts.find {it.key==clipTarget}?.name.orEmpty()
                    Text(if(clipTarget.isEmpty())"Auto-sync paused · "+name else "Syncing with "+name)
                    ShareButton("Turn off auto-sync",R.drawable.share_cross,false){s.cancelExchange();s.clip.disableAuto()}
                }
            }
        }
        if((!prefs.locked(mode) || unlocked) && current!=null && current?.setting==mode && !busy && current!=PersonalMode.CONTACT) {
            Text("Choose a recipient",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
            if(!app.sharing.nearby())ShareButton("Allow nearby access",R.drawable.share_devices,false){a.requestNearby()}
            if(current==PersonalMode.CLIP || current==PersonalMode.SYNC) {
                p.peers.forEach { pc ->
                    val connected=link.authenticated && app.link.peerId==pc.id
                    Panel { ItemLine(R.drawable.share_laptop,pc.name,if(connected && app.link.desktop?.clipboardAllowed!=true)"Enable clipboard in the PC connection panel" else if(connected)"Connected PC" else "Offline",if(!connected || !s.clip.permitted(pc.id))null else ({
                        val sync=current==PersonalMode.SYNC
                        scope.launch {
                            val ok=if(sync)s.clip.startPC(pc.id,true) else s.clip.manual(pc.id)
                            s.message.value=if(ok)if(sync)"Clipboard sync is on" else "Clipboard sent" else "Check clipboard access on the PC and keep Share open"
                            if(ok)s.armed.value=null
                        }
                    })) }
                }
            }
            p.shareContacts.forEach { phone -> Panel {
                ItemLine(R.drawable.share_phone,phone.name,if(phone.key in online)"Nearby · Wi-Fi Direct" else "Saved phone",
                    if(phone.key in online && (mode.setting!=PersonalMode.CLIP || s.clip.permitted(phone.key))) ({ s.saved(phone) }) else null)
                if(current==PersonalMode.LOCATION || current==PersonalMode.PIN)TextButton(onClick={s.remote(phone)}){Text(if(current==PersonalMode.PIN)"Send pin over the Internet" else "Invite over the Internet")}
            } }
            if(current==PersonalMode.LOCATION || current==PersonalMode.PIN)Text("Or tap phones with the other phone ready to receive.",color=ShareMuted)
        }
        if(busy || current!=null)TextButton(onClick={s.cancelExchange()}){Text("Cancel exchange")}
        if(msg.isNotBlank())Text(msg,color=ShareMuted)
        Spacer(Modifier.height(12.dp))
    }
}
