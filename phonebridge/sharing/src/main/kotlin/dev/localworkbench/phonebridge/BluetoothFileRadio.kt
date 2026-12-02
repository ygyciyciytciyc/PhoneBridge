package dev.localworkbench.phonebridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.os.ParcelUuid
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/** Cancelling a coroutine alone cannot wake a blocking Bluetooth read, accept or connect. */
internal suspend fun <T> closingOnCancel(socket:Closeable,block:suspend ()->T):T=coroutineScope {
    val guard=launch(Dispatchers.IO,start=CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { if(!isActive)runCatching { socket.close() } }
    }
    try { block() } finally { guard.cancel() }
}

@SuppressLint("MissingPermission")
internal class BluetoothFileRadio(private val app:SharingApplication,
    private val incoming:suspend (String,BluetoothSocket,SavedFileChannel)->Unit) {
    companion object {
        val permissions by lazy {ShareBluetooth.permissions+Manifest.permission.BLUETOOTH_CONNECT}
        private val service by lazy {ParcelUuid.fromString("efcdd793-ea63-4123-a423-9d4db3387ce4")}
        private fun hint(key:ByteArray,owner:String,psm:Int,slot:Long)=ShareKeys.mac(key,"l2cap/beacon/"+owner+"/"+psm+"/"+slot).copyOf(8)
        internal fun beacon(key:ByteArray,owner:String,psm:Int,slot:Long):ByteArray {
            require(psm in 1..65535)
            return byteArrayOf((psm ushr 8).toByte(),psm.toByte())+hint(key,owner,psm,slot)
        }
        internal fun recognize(data:ByteArray,keys:Map<String,ByteArray>,slot:Long):Pair<String,Int>? {
            if(data.size!=10)return null
            val psm=((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255)
            if(psm==0)return null
            val tag=data.copyOfRange(2,10)
            val peer=keys.entries.firstOrNull { (peer,key)->(slot-1..slot+1).any { MessageDigest.isEqual(tag,hint(key,peer,psm,it)) } } ?: return null
            return peer.key to psm
        }
    }
    val permitted get()=permissions.all(app::hasPermission)
    private val adapter get()=app.getSystemService(BluetoothManager::class.java)?.adapter
    private data class Endpoint(val device:BluetoothDevice,val psm:Int,val until:Long)
    private val endpoints=mutableMapOf<String,Endpoint>()
    val nearby=MutableStateFlow<Set<String>>(emptySet())
    // Doze can leave the controller advertising an old rotating hint. Keep a few anonymous
    // endpoints for a user-selected saved phone to authenticate. No file offer precedes authentication.
    private val anonymous=linkedMapOf<BluetoothDevice,Endpoint>()
    val hasCandidates=MutableStateFlow(false)
    private var keys=emptyMap<String,ByteArray>()
    private var receiver:Job?=null
    private var scanner:Job?=null
    private var nextScan=0L
    private val sessions=AtomicInteger(0)
    private fun publish(){nearby.value=endpoints.keys.toSet();hasCandidates.value=anonymous.isNotEmpty()}
    fun configure(saved:Map<String,ByteArray>,listen:Boolean,scan:Boolean) {
        keys=saved
        if(!permitted || saved.isEmpty() || !listen) { receiver?.cancel();receiver=null }
        else if(receiver==null)receiver=retry { listen() }
        endpoints.keys.retainAll(saved.keys);publish()
        if(!permitted || saved.isEmpty() || !scan) { scanner?.cancel();scanner=null;endpoints.clear();anonymous.clear();publish() }
        else if(scanner==null)scanner=retry { scan() }
    }
    private fun retry(block:suspend ()->Unit)=app.scope.launch {
        while(isActive) { try { block() } catch(e:CancellationException){throw e}
            catch(e:Exception){currentCoroutineContext().ensureActive();android.util.Log.i("PhoneBridgeFiles","Bluetooth files will retry: "+e.javaClass.simpleName)}
            delay(3000)
        }
    }
    private suspend fun listen()=coroutineScope {
        val a=adapter ?: return@coroutineScope
        val server=withContext(Dispatchers.IO){a.listenUsingInsecureL2capChannel()}
        server.use {
            closingOnCancel(server) {
                val ad=launch { advertise(a,server.psm) }
                try { while(isActive) {
                    val socket=withContext(Dispatchers.IO){server.accept()}
                    if(sessions.incrementAndGet()>3) { sessions.decrementAndGet();socket.close();continue }
                    val allowed=keys
                    app.scope.launch {
                        try { socket.use { closingOnCancel(socket) {
                            val auth=timed(socket,6500) { SavedFileChannel.accept(socket.inputStream,socket.outputStream,allowed,ShareKeys.publicKey) }
                            if(auth.first in keys) incoming(auth.first,socket,auth.second)
                        } } } catch(e:CancellationException){throw e}
                        catch(e:Exception){android.util.Log.i("PhoneBridgeFiles","Bluetooth file offer closed: "+e.javaClass.simpleName)}
                        finally {sessions.decrementAndGet()}
                    }
                } } finally { ad.cancel() }
            }
        }
    }
    private suspend fun advertise(a:BluetoothAdapter,psm:Int)=coroutineScope {
        val advertiser=requireNotNull(a.bluetoothLeAdvertiser)
        val start=CompletableDeferred<AdvertisingSet>();val failed=CompletableDeferred<Unit>()
        val callback=object:AdvertisingSetCallback(){
            override fun onAdvertisingSetStarted(set:AdvertisingSet?,power:Int,status:Int){
                if(set!=null && status==ADVERTISE_SUCCESS)start.complete(set) else start.completeExceptionally(IOException("Bluetooth advertisement unavailable"))
            }
            override fun onAdvertisingDataSet(set:AdvertisingSet?,status:Int){ if(status!=ADVERTISE_SUCCESS)failed.complete(Unit) }
            override fun onAdvertisingSetStopped(set:AdvertisingSet?){failed.complete(Unit)}
        }
        fun packet(index:Int):ByteArray {
            val entries=keys.entries.toList();check(entries.isNotEmpty())
            return beacon(entries[index%entries.size].value,ShareKeys.publicKey,psm,System.currentTimeMillis()/BluetoothPresence.SLOT_MS)
        }
        fun ad(bytes:ByteArray)=AdvertiseData.Builder().addServiceData(service,bytes).build()
        val params=AdvertisingSetParameters.Builder().setLegacyMode(true).setConnectable(true).setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM).build()
        try {
            var index=0;var last=packet(index)
            advertiser.startAdvertisingSet(params,ad(last),null,null,null,callback)
            val set=withTimeoutOrNull(6000){start.await()} ?: throw IOException("Bluetooth advertisement timed out")
            while(isActive) {
                if(withTimeoutOrNull(BluetoothPresence.DWELL_MS){failed.await();true}==true)throw IOException("Bluetooth advertisement stopped")
                index=(index+1)%keys.size.coerceAtLeast(1);val next=packet(index)
                if(!next.contentEquals(last)) {set.setAdvertisingData(ad(next));last=next}
            }
        } finally { runCatching { advertiser.stopAdvertisingSet(callback) } }
    }
    private suspend fun scan() {
        delay((nextScan-SystemClock.elapsedRealtime()).coerceAtLeast(0))
        val s=adapter?.bluetoothLeScanner ?: return
        val failed=CompletableDeferred<Unit>();var live=true
        val cb=object:ScanCallback() {
            override fun onScanFailed(errorCode:Int){failed.complete(Unit)}
            override fun onScanResult(type:Int,r:ScanResult){
                if(!live || SystemClock.elapsedRealtime()-r.timestampNanos/1_000_000L>10_000)return
                val data=r.scanRecord?.getServiceData(service) ?: return
                if(data.size!=10)return
                val psm=((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255);if(psm==0)return
                val endpoint=Endpoint(r.device,psm,SystemClock.elapsedRealtime()+maxOf(24_000L,keys.size*4000L))
                anonymous.remove(r.device);anonymous[r.device]=endpoint
                while(anonymous.size>6)anonymous.remove(anonymous.keys.first())
                recognize(data,keys,System.currentTimeMillis()/BluetoothPresence.SLOT_MS)?.let{endpoints[it.first]=endpoint};publish()
            }
        }
        try {
            val filter=ScanFilter.Builder().setServiceData(service,byteArrayOf()).build()
            nextScan=SystemClock.elapsedRealtime()+7000
            s.startScan(listOf(filter),ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(),cb)
            while(currentCoroutineContext().isActive && adapter?.bluetoothLeScanner!=null) {
                if(withTimeoutOrNull(2400){failed.await();true}==true)return
                endpoints.entries.removeAll { it.value.until<=SystemClock.elapsedRealtime() };anonymous.entries.removeAll{it.value.until<=SystemClock.elapsedRealtime()};publish()
            }
        } finally {live=false;runCatching{s.stopScan(cb)}}
    }
    suspend fun <T> connect(peer:String,key:ByteArray,use:suspend (BluetoothSocket,SavedFileChannel)->T):T {
        val deadline=SystemClock.elapsedRealtime()+25_000
        val attempted=mutableMapOf<Pair<BluetoothDevice,Int>,Long>()
        while(currentCoroutineContext().isActive && SystemClock.elapsedRealtime()<deadline){
            val now=SystemClock.elapsedRealtime()
            val end=(listOfNotNull(endpoints[peer])+anonymous.values.reversed()).firstOrNull{it.until>now && (attempted[it.device to it.psm] ?: 0L)<=now}
            if(end==null){delay(250);continue}
            var authenticated=false
            try {
                val socket=end.device.createInsecureL2capChannel(end.psm)
                return socket.use { closingOnCancel(socket) {
                    val ch=timed(socket,minOf(7500,(deadline-SystemClock.elapsedRealtime()).coerceAtLeast(1))) {
                        socket.connect();SavedFileChannel.connect(socket.inputStream,socket.outputStream,key,ShareKeys.publicKey,peer)
                    }
                    authenticated=true
                    use(socket,ch)
                } }
            }catch(e:Exception){
                currentCoroutineContext().ensureActive()
                // An advertisement may outlive its listener when Share moves between Home and the receiver.
                // Retry only before handing over a file offer. Never repeat a transfer with uncertain delivery.
                if(authenticated || (e !is IOException && e !is IllegalArgumentException))throw e
                attempted[end.device to end.psm]=SystemClock.elapsedRealtime()+2200L
                if(endpoints[peer]==end){endpoints.remove(peer);publish()}
                delay(550)
            }
        }
        throw IOException("Saved phone did not answer over Bluetooth")
    }
    /** A hard deadline closes the actual socket. A successful operation keeps it open. */
    suspend fun <T> timed(socket:Closeable,ms:Long,block:()->T):T=coroutineScope {
        val timer=launch(Dispatchers.IO){delay(ms);runCatching{socket.close()}}
        try {withContext(Dispatchers.IO){block()}}finally{timer.cancel()}
    }
}
