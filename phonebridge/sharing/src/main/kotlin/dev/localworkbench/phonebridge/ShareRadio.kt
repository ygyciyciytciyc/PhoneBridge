package dev.localworkbench.phonebridge

import android.annotation.SuppressLint
import android.net.wifi.p2p.*
import android.os.Looper
import kotlinx.coroutines.*
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.coroutines.resume

data class ShareRoute(val owner:Boolean,val iface:String,val local:InetAddress,val host:InetAddress)

@SuppressLint("MissingPermission")
class ShareRadio(private val app: SharingApplication) {
    private val manager get()=requireNotNull(app.getSystemService(WifiP2pManager::class.java)) { "Wi-Fi Direct is unavailable" }
    private var channel:WifiP2pManager.Channel?=null
    private var joining=false
    private val owned=app.getSharedPreferences("file-group",android.content.Context.MODE_PRIVATE)
    private fun tracked(name:String):Boolean = owned.getString("group","")==name || owned.contains("used/"+name)
    private fun record(name:String) {
        val recent=owned.all.filter { it.key.startsWith("used/") }.entries.sortedByDescending { (it.value as? Long) ?: 0L }
        owned.edit().apply {
            recent.drop(11).forEach { remove(it.key) }
            putLong("used/"+name,System.currentTimeMillis());putString("group",name)
        }.apply()
    }
    private suspend fun info(c:WifiP2pManager.Channel):WifiP2pGroup? = withTimeout(3500) {
        suspendCancellableCoroutine { wait -> manager.requestGroupInfo(c) { if(wait.isActive)wait.resume(it) } }
    }
    private suspend fun address(c:WifiP2pManager.Channel):WifiP2pInfo? = withTimeout(3500) {
        suspendCancellableCoroutine { wait -> manager.requestConnectionInfo(c) { if(wait.isActive)wait.resume(it) } }
    }
    private suspend fun action(call:(WifiP2pManager.ActionListener)->Unit):Int = withTimeout(4000) {
        suspendCancellableCoroutine { wait -> call(object:WifiP2pManager.ActionListener {
            override fun onSuccess(){ if(wait.isActive)wait.resume(-1) }
            override fun onFailure(reason:Int){ if(wait.isActive)wait.resume(reason) }
        }) }
    }
    suspend fun open(grant:ShareGrant,owner:Boolean,frequency:Int=0):ShareRoute = withContext(Dispatchers.Main.immediate) {
        val c=manager.initialize(app,Looper.getMainLooper(),null)
        channel=c
        val config=WifiP2pConfig.Builder().setNetworkName(grant.ssid).setPassphrase(grant.psk)
            .enablePersistentMode(false).apply { if (owner && frequency > 0) setGroupOperatingFrequency(frequency) }.build()
        var previous=info(c)
        if(previous!=null && previous.networkName!=grant.ssid && tracked(previous.networkName)) {
            action { manager.removeGroup(c,it) }
            withTimeout(4500) { while(info(c)!=null)delay(200) }
            previous=null
        }
        require(previous==null || previous.networkName==grant.ssid) { "Another Wi-Fi Direct group is active" }
        record(grant.ssid)
        var code=0
        withTimeout(50_000) {
            var nextAttempt=0L
            while(true) {
                val group=info(c)
                if(group!=null && group.networkName==grant.ssid && group.isGroupOwner==owner) {
                    val ip=address(c)?.takeIf { it.groupFormed && it.isGroupOwner==owner }?.groupOwnerAddress
                    val local=NetworkInterface.getByName(group.`interface`)?.inetAddresses?.toList()?.filterIsInstance<Inet4Address>()?.firstOrNull()
                    if(ip!=null && local!=null && (!owner || ip==local)) return@withTimeout ShareRoute(owner,group.`interface`,local,ip)
                }
                val now=android.os.SystemClock.elapsedRealtime()
                if(group==null && now>=nextAttempt) {
                    joining=true
                    code=action { if(owner)manager.createGroup(c,config,it) else manager.connect(c,config,it) }
                    android.util.Log.i("PhoneBridgeFiles","Wi-Fi Direct "+(if(owner)"owner" else "client")+" request "+code)
                    nextAttempt=now+if(code<0)18_000L else 2_500L
                }
                delay(550)
            }
            @Suppress("UNREACHABLE_CODE") error("Wi-Fi Direct unavailable ($code)")
        }
    }
    suspend fun close(grant:ShareGrant) = withContext(NonCancellable+Dispatchers.Main.immediate) {
        val c=channel ?: return@withContext
        runCatching {
            val group=info(c)
            if(group?.networkName==grant.ssid) {
                action { manager.removeGroup(c,it) }
                withTimeoutOrNull(4500) { while(info(c)?.networkName==grant.ssid)delay(150) }
            }
            else if(group==null && joining) action { manager.cancelConnect(c,it) }
        }
        // Keep the bounded ownership record. Android can finish creating a group after cancellation.
        channel=null; joining=false; c.close()
    }
}
