package dev.localworkbench.phonebridge

import android.annotation.SuppressLint
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.coroutines.resume

/** An anonymous DNS-SD record is recognizable only with the key exchanged at a physical tap. */
@SuppressLint("MissingPermission")
class ShareDirectory(private val app: SharingApplication, private val share:FileSharing) {
    val reachable = MutableStateFlow<Set<String>>(emptySet())
    private val service = "_pbfiles._tcp"
    private val manager get() = app.getSystemService(WifiP2pManager::class.java)
    private data class Presence(val salt:String, val at:Long)
    private val seen = mutableMapOf<String,Presence>()
    private var keys = emptyMap<String,ByteArray>()
    private var salt = ""
    private var publishPresence = false
    private var channel:WifiP2pManager.Channel? = null
    val browsing get() = channel != null
    private var scanning:Job? = null
    private var receiving:Job? = null
    private var pendingId = ""
    private var pendingKey = ""
    private var pendingSalt = ""
    var agreedVersion=2;private set
    var agreedBands=0;private set
    private var accepted:CompletableDeferred<Boolean>? = null
    private var epoch = 0

    fun stop() {
        epoch++
        scanning?.cancel()
        receiving?.cancel()
        accepted?.complete(false)
        channel?.close()
        channel = null
        keys = emptyMap()
        seen.clear()
        reachable.value = emptySet()
    }

    private suspend fun action(call:(WifiP2pManager.ActionListener)->Unit) =
        withTimeoutOrNull(4500) {
            suspendCancellableCoroutine { wait ->
                call(object:WifiP2pManager.ActionListener {
                    override fun onSuccess() { if(wait.isActive) wait.resume(true) }
                    override fun onFailure(reason:Int) { if(wait.isActive) wait.resume(false) }
                })
            }
        } == true

    private fun record(fields:Map<String,String>):WifiP2pDnsSdServiceInfo =
        WifiP2pDnsSdServiceInfo.newInstance("pb"+b64(ShareKeys.randomBytes(6)).lowercase(),service,fields)

    fun configure(wanted:Map<String,ByteArray>, announce:Boolean) {
        if(wanted.keys==keys.keys && (wanted.isEmpty() || (channel!=null && publishPresence==announce))) return
        stop()
        if(wanted.isEmpty()) return
        val wifi = manager ?: return
        val generation = epoch
        keys = wanted
        publishPresence = announce
        val c = wifi.initialize(app, Looper.getMainLooper()) {
            if(epoch==generation) {
                Log.i("PhoneBridgeFiles","Reopening private discovery after radio service change")
                stop()
                val stopped=epoch
                app.scope.launch {delay(1400);if(epoch==stopped)share.refresh()}
            }
        } ?: return
        channel = c
        salt = b64(ShareKeys.randomBytes(12))
        wifi.setDnsSdResponseListeners(c, { _,_,_ -> }, { domain,fields,_ ->
            if(epoch==generation && domain.lowercase().trimEnd('.').endsWith(".$service.local")) onRecord(fields)
        })
        scanning = app.scope.launch {
            // A type-only browse requests PTR records. The private proofs live in TXT records.
            val request = WifiP2pDnsSdServiceRequest.newInstance()
            while(!action { wifi.addServiceRequest(c,request,it) }) delay(1200)
            for(key in if (announce) keys.values else emptyList()) {
                val beacon = record(mapOf("t" to "b","s" to salt,"h" to ShareKeys.proof(key,"b/$salt")))
                while(!action { wifi.addLocalService(c,beacon,it) }) delay(1200)
            }
            Log.i("PhoneBridgeFiles","Private saved-device discovery ready")
            var emptySince=SystemClock.elapsedRealtime()
            while(isActive) {
                val ok=action { wifi.discoverServices(c,it) }
                if(!ok)Log.i("PhoneBridgeFiles","Private discovery scan will retry")
                val now=SystemClock.elapsedRealtime()
                if(seen.isNotEmpty() || accepted!=null || receiving?.isActive==true)emptySince=now
                if(now-emptySince>35_000 && accepted==null && receiving?.isActive!=true) {
                    // A previous group teardown can invalidate this channel's registered services.
                    app.scope.launch { if(epoch==generation){stop();share.refresh()} }
                    return@launch
                }
                seen.entries.removeAll { SystemClock.elapsedRealtime()-it.value.at>45_000 }
                reachable.value=seen.keys.toSet()
                delay(5700L+kotlin.random.Random.nextLong(2500))
            }
        }
    }

    private fun onRecord(f:Map<String,String>) {
        val s=f["s"] ?:return
        val h=f["h"] ?:return
        if(s.length!=16 || h.length!=22 || f.size>6) return
        when(f["t"]) {
            "b" -> {
                if(!publishPresence || s==salt) return
                val key=keys.entries.firstOrNull { ShareKeys.matches(h,ShareKeys.proof(it.value,"b/$s")) } ?:return
                if(key.key !in seen)Log.i("PhoneBridgeFiles","Recognized a saved device over Wi-Fi Direct")
                seen[key.key]=Presence(s,SystemClock.elapsedRealtime())
                reachable.value=seen.keys.toSet()
            }
            "o", "p" -> {
                val personal = f["t"] == "p"
                val mode = if (personal) PersonalMode.entries.find { it.name == f["m"] } ?: return else null
                val id=f["i"] ?:return
                val pin=f["p"] ?:return
                if(receiving?.isActive==true)return
                val label=if(mode==null) "o/$s/$id/$pin" else "personal/${mode.name}/$s/$id/$pin"
                val key=keys.entries.firstOrNull { ShareKeys.matches(h,ShareKeys.proof(it.value,label)) } ?:return
                val viaBluetooth = s != salt
                if (viaBluetooth && !BluetoothPresence.acceptsSalt(key.value,ShareKeys.publicKey,s,
                        System.currentTimeMillis()/BluetoothPresence.SLOT_MS)) return
                if (mode == null && !share.canReceiveSaved(viaBluetooth)) return
                val contact=share.contacts().firstOrNull { it.key==key.key } ?:return
                if (mode != null && !app.personal.canReceive(mode, contact)) return
                val allow=f["v"].orEmpty().split(".")
                val version=(allow.firstOrNull()?.toIntOrNull() ?: 1).coerceIn(1,3)
                val bands=(allow.getOrNull(1)?.toIntOrNull() ?: 0) and ShareRadio.capabilities(app)
                val grant=runCatching { ShareKeys.grant(key.value,id,pin).copy(version=version,bands=bands) }.getOrNull() ?:return
                val c=channel ?:return
                val wifi=manager ?:return
                val ack=record(mapOf("t" to "a","s" to s,"i" to id,"h" to ShareKeys.proof(key.value,"a/$s/$id"))+if(version>=3) mapOf("v" to "3.$bands") else emptyMap())
                receiving=app.scope.launch {
                    try {
                        if(mode != null) {
                            if(action { wifi.addLocalService(c,ack,it) }) {
                                delay(13_000)
                                app.personal.beginPhone(contact,grant,mode,false)
                            }
                        } else share.receiveSaved(contact,grant,viaBluetooth) {
                            action { wifi.addLocalService(c,ack,it) }.also { added ->
                                if (added) Log.i("PhoneBridgeFiles","Accepted a saved-device offer")
                            }
                        }
                    } finally {
                        if (channel === c) action { wifi.removeLocalService(c,ack,it) }
                    }
                }
            }
            "a" -> {
                val id=f["i"] ?:return
                val key=keys[pendingKey] ?:return
                if(id==pendingId && s==pendingSalt && ShareKeys.matches(h,ShareKeys.proof(key,"a/$s/$id"))){
                    val cap=f["v"].orEmpty().split(".");agreedVersion=if(cap.first()=="3")3 else 2
                    agreedBands=(cap.getOrNull(1)?.toIntOrNull() ?: 0) and ShareRadio.capabilities(app);accepted?.complete(true)
                }
            }
        }
    }

    suspend fun offer(contact:ShareContact,grant:ShareGrant,discoverySalt:String?=null,mode:PersonalMode?=null):Boolean {
        val s=discoverySalt ?: seen[contact.key]?.salt ?:return false
        val key=keys[contact.key] ?:return false
        val c=channel ?:return false
        val wifi=manager ?:return false
        val ack=CompletableDeferred<Boolean>()
        val id=grant.id
        val label=if(mode==null) "o/$s/$id/"+grant.pin else "personal/${mode.name}/$s/$id/"+grant.pin
        val fields=mutableMapOf("t" to if(mode==null)"o" else "p","s" to s,"i" to id,"p" to grant.pin,"h" to ShareKeys.proof(key,label))
        if(mode==null)fields["v"]="3."+ShareRadio.capabilities(app)
        if(mode!=null) fields["m"]=mode.name
        val item=record(fields)
        accepted=ack;pendingId=id;pendingKey=contact.key;pendingSalt=s
        return try {
            if(!action { wifi.addLocalService(c,item,it) })return false
            action { wifi.discoverServices(c,it) }
            withTimeoutOrNull(32_000) { ack.await() }==true
        } finally {
            if(channel===c)action { wifi.removeLocalService(c,item,it) }
            accepted=null;pendingId="";pendingKey="";pendingSalt=""
        }
    }
}
