package dev.localworkbench.phonebridge

import android.net.InetAddresses
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

@Composable internal fun EnginePreferences(a:ShareExperienceActivity,p:Prefs,enabled:Boolean) {
    val app=a.app
    Text("File transfer engine",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
    Panel {Column(Modifier.selectableGroup()){
        listOf(false to "Classic",true to "Enhanced").forEach{(value,label)->
            Row(Modifier.fillMaxWidth().selectable(p.enhancedFiles==value,enabled=enabled,role=Role.RadioButton){
                if(!value)a.stopSync()
                app.set{it.copy(enhancedFiles=value)}
                if(value && !app.localNetworkAllowed)a.requestNearby()
            }.padding(12.dp),verticalAlignment=Alignment.CenterVertically){
                RadioButton(p.enhancedFiles==value,null);Text(label,Modifier.padding(start=12.dp))
            }
        }
    }}
    if(!p.enhancedFiles)return
    val pc=p.filePeer
    val status by app.enhanced.status.collectAsState()
    val port by app.enhanced.usb.port.collectAsState()
    if(p.peers.isEmpty()){Text("Pair a desktop in Devices to use local network or USB transfers.",color=ShareMuted);return}
    if(p.peers.size>1)Panel {p.peers.forEach{peer->
        TextButton(enabled=enabled && p.syncTree.isEmpty(),onClick={app.set{it.copy(fileDesktop=peer.id)}}) {
            RadioButton(pc?.id==peer.id,null);Text(peer.name)
        }
    }}
    if(pc==null)return
    var host by remember(pc.id,p.fileAddresses){mutableStateOf(p.fileAddresses[pc.id].orEmpty())}
    val valid=host.isBlank() || runCatching{localAddress(InetAddresses.parseNumericAddress(host))}.getOrDefault(false)
    OutlinedTextField(host,{host=it.trim()},label={Text("Desktop IP address")},supportingText={Text("Use the address shown in the desktop Files panel for Wi-Fi, Ethernet or USB tethering. Leave blank for Wi-Fi Direct.")},
        singleLine=true,isError=!valid,enabled=enabled)
    TextButton(enabled=enabled && valid && host!=p.fileAddresses[pc.id].orEmpty(),onClick={app.set{it.copy(fileAddresses=it.fileAddresses+(pc.id to host))}}){Text("Save address")}
    if(status.isNotBlank())Text(status,color=ShareMuted)
    TextButton(enabled=enabled,onClick={if(port==0)app.enhanced.usb.connect() else app.enhanced.usb.close()}){Text(if(port==0)"Connect USB cable" else "Disconnect USB cable")}
    Text("Continuous folder sync",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
    Text("Copy new and changed files from one phone folder to "+pc.name+". Deleted files stay on the desktop.",color=ShareMuted)
    TextButton(enabled=enabled,onClick={if(p.syncTree.isEmpty())a.chooseSyncFolder() else a.stopSync()}){Text(if(p.syncTree.isEmpty())"Choose folder to sync" else "Stop folder sync")}
}
