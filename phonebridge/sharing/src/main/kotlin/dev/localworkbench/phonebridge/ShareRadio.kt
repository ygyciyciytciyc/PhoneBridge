package dev.localworkbench.phonebridge

import android.annotation.SuppressLint
import android.net.wifi.p2p.*
import android.os.Looper
import kotlinx.coroutines.*
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.coroutines.resume

data class ShareRoute(val owner:Boolean,val iface:String,val local:InetAddress,val host:InetAddress,val mhz:Int=0)

@SuppressLint("MissingPermission")
class ShareRadio(private val app: SharingApplication) {
    companion object {
        const val FIVE=1;const val SIX=2
        fun capabilities(ctx:android.content.Context):Int = runCatching {
            val wifi=ctx.getSystemService(android.net.wifi.WifiManager::class.java)
            val p2p=ctx.getSystemService(WifiP2pManager::class.java)
            (if(wifi.is5GHzBandSupported)FIVE else 0) or (if(android.os.Build.VERSION.SDK_INT>=36 &&
                wifi.is6GHzBandSupported && p2p.isWiFiDirectR2Supported && p2p.isPccModeSupported) SIX else 0)
        }.getOrDefault(0)
        fun order(bands:Int)=buildList {if(bands and SIX!=0)add(6);if(bands and FIVE!=0)add(5);add(0)}
    }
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
    suspend fun open(grant:ShareGrant,owner:Boolean,frequency:Int=0,onRetry:()->Unit={}):ShareRoute = withContext(Dispatchers.Main.immediate) {
        val bands=if(grant.version>=3 && frequency==0)grant.bands and capabilities(app) else 0
        for((index,band) in order(bands).withIndex()) {
            if(index>0)onRetry()
            try { return@withContext attempt(grant,owner,frequency,band) }
            catch(e:Exception) {
                currentCoroutineContext().ensureActive()
                if(band==0 || e.message=="Another Wi-Fi Direct group is active")throw e
                android.util.Log.i("PhoneBridgeFiles","Trying the next Wi-Fi Direct band after "+band+" GHz")
                close(grant);delay(500)
            }
        }
        error("Wi-Fi Direct unavailable")
    }
    private suspend fun attempt(grant:ShareGrant,owner:Boolean,frequency:Int,band:Int):ShareRoute {
        val c=manager.initialize(app,Looper.getMainLooper(),null)
        channel=c
        val config=WifiP2pConfig.Builder().setNetworkName(grant.ssid).setPassphrase(grant.psk)
            .enablePersistentMode(false).apply {
                when {frequency>0 && owner->setGroupOperatingFrequency(frequency)
                    band==6 && android.os.Build.VERSION.SDK_INT>=36->{ setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_6GHZ)
                        setPccModeConnectionType(WifiP2pConfig.PCC_MODE_CONNECTION_TYPE_R2_ONLY) }
                    band==5->setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)}
            }.build()
        var previous=info(c)
        if(previous!=null && previous.networkName!=grant.ssid && tracked(previous.networkName)) {
            action { manager.removeGroup(c,it) }
            withTimeout(4500) { while(info(c)!=null)delay(200) }
            previous=null
        }
        require(previous==null || previous.networkName==grant.ssid) { "Another Wi-Fi Direct group is active" }
        record(grant.ssid)
        var code=0
        return withTimeout(when(band){6->23_000L;5->32_000L;else->50_000L}) {
            var nextAttempt=0L
            while(true) {
                val group=info(c)
                if(group!=null && group.networkName==grant.ssid && group.isGroupOwner==owner) {
                    val ip=address(c)?.takeIf { it.groupFormed && it.isGroupOwner==owner }?.groupOwnerAddress
                    val local=NetworkInterface.getByName(group.`interface`)?.inetAddresses?.toList()?.filterIsInstance<Inet4Address>()?.firstOrNull()
                    val correct=when(band){6->group.frequency in 5925..7125;5->group.frequency in 4900..5924;else->true}
                    if(correct && ip!=null && local!=null && (!owner || ip==local) && (!owner || band==0 || group.clientList.isNotEmpty()))
                        return@withTimeout ShareRoute(owner,group.`interface`,local,ip,group.frequency)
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
