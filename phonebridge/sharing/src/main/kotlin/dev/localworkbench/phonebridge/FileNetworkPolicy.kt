package dev.localworkbench.phonebridge

import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities as NC
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.sp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.localworkbench.sharing.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.UUID

@Serializable enum class MobileFiles(val label:String){ASK("Ask every transfer"),ALWAYS("Always continue"),BLOCK("Never use mobile data")}
data class InternetPath(val network:Network,val mode:LocationNetwork,val metered:Boolean)
data class FileCostPrompt(val id:String,val peer:String,val challenge:String)
class FileConsentException(message:String):IOException(message)
class FileNetworkPolicy(private val app:SharingApplication){
    val prompt=MutableStateFlow<FileCostPrompt?>(null)
    private var answer:CompletableDeferred<String>?=null
    private val nm=app.getSystemService(NotificationManager::class.java)
    private val cm=app.getSystemService(ConnectivityManager::class.java)
    init{
        nm.createNotificationChannel(NotificationChannel("file-route","File connection changes",NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel("file-data-cost","Mobile data for file transfers",NotificationManager.IMPORTANCE_HIGH))
    }
    fun path():InternetPath? {
        val n=cm.activeNetwork ?: return null;val c=cm.getNetworkCapabilities(n) ?:return null
        if(!c.hasCapability(NC.NET_CAPABILITY_INTERNET) || !c.hasCapability(NC.NET_CAPABILITY_VALIDATED) || c.hasTransport(NC.TRANSPORT_VPN))return null
        val mode=when {c.hasTransport(NC.TRANSPORT_CELLULAR)->LocationNetwork.CELLULAR
            c.hasTransport(NC.TRANSPORT_WIFI)->LocationNetwork.WIFI
            else->return null}
        return InternetPath(n,mode,mode==LocationNetwork.CELLULAR || !c.hasCapability(NC.NET_CAPABILITY_NOT_METERED))
    }
    private fun notify(id:Int,b:Notification.Builder){if(nm.areNotificationsEnabled())runCatching{nm.notify(id,b.build())}}
    fun notice(text:String){
        val b=Notification.Builder(app,"file-route").setSmallIcon(R.drawable.share_link).setContentTitle("File transfer connection")
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setOnlyAlertOnce(true).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE)
        notify(122,b)
    }
    fun respond(id:String,challenge:String,choice:String){
        val q=prompt.value ?: return
        if(q.id==id && q.challenge==challenge && choice in setOf("once","always","abort"))answer?.complete(choice)
    }
    suspend fun permit(id:String,peer:String,route:InternetPath,once:Boolean):Boolean=withContext(Dispatchers.Main.immediate){
        if(!app.prefs.value.internetFileHandoff)throw FileConsentException("Internet continuation is off")
        if(!route.metered)return@withContext false
        if(app.sharing.queueBlocksMetered)throw FileConsentException("Waiting for an unmetered transfer connection")
        when(app.prefs.value.mobileFiles){
            MobileFiles.BLOCK->throw FileConsentException("Mobile data is blocked. The partial file was kept.")
            MobileFiles.ALWAYS->return@withContext true
            MobileFiles.ASK->if(once)return@withContext true
        }
        check(prompt.value==null)
        val q=FileCostPrompt(id,peer,UUID.randomUUID().toString());val result=CompletableDeferred<String>();answer=result;prompt.value=q
        val open=Intent(app,ShareExperienceActivity::class.java).setAction("dev.localworkbench.phonebridge.TRANSFERS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val b=Notification.Builder(app,"file-data-cost").setSmallIcon(R.drawable.share_link).setContentTitle("Continue using mobile data?")
            .setContentText("The nearby link ended. Continuing may use your data allowance.").setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).setContentIntent(PendingIntent.getActivity(app,123,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        listOf("once" to "This time","always" to "Always","abort" to "Abort").forEachIndexed{i,(v,label)->
            val intent=Intent(app,FileCostAction::class.java).setIdentifier(q.challenge+v).putExtra("id",id).putExtra("challenge",q.challenge).putExtra("choice",v)
            val pi=PendingIntent.getBroadcast(app,130+i,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null,label,pi).build())
        }
        notify(123,b)
        try{val choice=withTimeoutOrNull(120_000){result.await()} ?: "abort"
            if(choice=="abort")throw FileConsentException("Mobile continuation stopped. The partial file was kept.")
            if(!app.prefs.value.internetFileHandoff || app.prefs.value.mobileFiles==MobileFiles.BLOCK)throw FileConsentException("Internet continuation was disabled")
            if(choice=="always")app.settings.edit{it.copy(mobileFiles=MobileFiles.ALWAYS)}
            true
        }finally{prompt.value=null;answer=null;nm.cancel(123)}
    }
}
class FileCostAction:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){
    (context.applicationContext as SharingApplication).fileNetworks.respond(intent.getStringExtra("id").orEmpty(),intent.getStringExtra("challenge").orEmpty(),intent.getStringExtra("choice").orEmpty())
}}
@Composable internal fun FileInternetPreferences(app:SharingApplication,p:Prefs) {
    Text("When devices move apart",style=MaterialTheme.typography.titleMedium)
    Panel{Column(Modifier.padding(12.dp)){
        Row(verticalAlignment=Alignment.CenterVertically){Text("Continue files over the internet",Modifier.weight(1f));ShareSwitch(p.internetFileHandoff,{v->app.set{it.copy(internetFileHandoff=v)}})}
        Text("The devices exchange direct connection details while nearby. Small connection checks can use mobile data. File contents stay between the devices.",color=ShareMuted,fontSize=13.sp,lineHeight=18.sp)
        if(p.internetFileHandoff){
            Text("Mobile or metered data",Modifier.padding(top=10.dp))
            Column(Modifier.selectableGroup()){MobileFiles.entries.forEach{ v->val selected=v==p.mobileFiles
                Row(Modifier.fillMaxWidth().clip(tileShape).then(if(selected)Modifier.background(ShareSelected) else Modifier)
                    .selectable(selected,role=Role.RadioButton){app.set{it.copy(mobileFiles=v)}}.heightIn(min=45.dp).padding(horizontal=12.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    ShareIcon(when(v){MobileFiles.ASK->R.drawable.share_info;MobileFiles.ALWAYS->R.drawable.share_link;MobileFiles.BLOCK->R.drawable.share_cross},size=17)
                    Text(v.label,Modifier.weight(1f),fontSize=14.sp);if(selected)ShareIcon(R.drawable.share_check,size=18,color=ShareAccent)
                }
            }}
        }
    }}
}
@Composable internal fun FileCostDialog(app:SharingApplication){
    val q by app.fileNetworks.prompt.collectAsState();q?.let{x->
        fun choose(c:String)=app.fileNetworks.respond(x.id,x.challenge,c)
        AlertDialog(onDismissRequest={},title={Text("Continue using mobile data?")},text={Text("The nearby connection to "+x.peer+" ended. Continuing this file transfer may use your mobile data allowance.")},
            confirmButton={Column{TextButton(onClick={choose("once")}){Text("Continue this time")};TextButton(onClick={choose("always")}){Text("Always continue")}}},
            dismissButton={TextButton(onClick={choose("abort")}){Text("Abort")}})
    }
}
