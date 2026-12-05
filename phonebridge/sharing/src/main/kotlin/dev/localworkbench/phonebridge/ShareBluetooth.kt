package dev.localworkbench.phonebridge

import android.Manifest.permission.BLUETOOTH_ADVERTISE
import android.Manifest.permission.BLUETOOTH_SCAN
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException

/** Non-connectable BLE advertisements carry presence only. Shared files and their offers use Wi-Fi Direct. */
@SuppressLint("MissingPermission")
internal class ShareBluetooth(private val app: SharingApplication) {
    companion object {
        val permissions = listOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        private val service = ParcelUuid.fromString("f1caa8e2-f633-44b9-9aa4-c9bcfdb1d9ab")
        private const val LOG = "PhoneBridgeBle"
    }

    private val adapter get() = app.getSystemService(BluetoothManager::class.java)?.adapter
    private data class Presence(val match: BluetoothPresence.Match, val expires: Long)
    private val seen = mutableMapOf<String, Presence>()
    val receivers = MutableStateFlow<Set<String>>(emptySet())
    val looking = MutableStateFlow<Set<String>>(emptySet())
    private var keys = emptyMap<String, ByteArray>()
    private var scanJob: Job? = null
    // Only the current registration may publish results or clear the discovery list.
    private var activeScan: ScanCallback? = null
    private var advertiseJob: Job? = null
    private var sender = false
    private var readyDesktop: String? = null
    private var nextScan = 0L
    val permitted get() = permissions.all(app::hasPermission)

    fun receiverSalt(peer: String): String? = seen[peer]?.takeIf {
        !it.match.looking && it.expires > SystemClock.elapsedRealtime() && peer in keys
    }?.match?.salt

    fun configure(saved: Map<String, ByteArray>, advertise: Boolean, searching: Boolean = false, desktop: String? = null) {
        if (keys !== saved) {
            keys = saved
            seen.keys.retainAll(saved.keys)
            publish()
        }
        sender = searching
        readyDesktop = desktop
        if (saved.isEmpty() || !permitted) {
            scanJob?.cancel(); scanJob = null
            seen.clear(); publish()
        } else if (scanJob == null) scanJob = radio { scan() }
        if (!advertise || saved.isEmpty() || !permitted) {
            advertiseJob?.cancel(); advertiseJob = null
        } else if (advertiseJob == null) advertiseJob = radio { advertise() }
    }

    private fun publish() {
        receivers.value = seen.filterValues { !it.match.looking }.keys
        looking.value = seen.filterValues { it.match.looking }.keys
    }

    private fun radio(block: suspend () -> Unit) = app.scope.launch {
        while (isActive) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.i(LOG, "Bluetooth discovery will retry: " + e.javaClass.simpleName) }
            delay(6000)
        }
    }

    private suspend fun scan() {
        delay((nextScan - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        val scanner = adapter?.bluetoothLeScanner ?: return
        val failed = CompletableDeferred<Int>()
        var cachedKeys = keys
        var cachedSlot = -1L
        val cache = mutableMapOf<String, BluetoothPresence.Match?>()
        val timeout = BluetoothScanTimeout(SystemClock.elapsedRealtime())
        var renew = false
        val callback = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) { failed.complete(errorCode) }
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (activeScan !== this) return
                val data = result.scanRecord?.getServiceData(service) ?: return
                if(data.size==10 && (data[0].toInt() and 0x80)!=0){
                    val pc=readyDesktop ?: app.prefs.value.peer?.discoveryId ?: return
                    keys[pc]?.let { k->BluetoothPresence.ownerWindow(k,data,System.currentTimeMillis()/BluetoothPresence.READY_SLOT_MS)?.let{w->
                        timeout.received(SystemClock.elapsedRealtime())
                        app.link.wifi.ownerReady(pc,w,data)
                    } }
                    return
                }
                if (data.size != 10) return
                val slot = System.currentTimeMillis() / BluetoothPresence.SLOT_MS
                if (cachedKeys !== keys || cachedSlot != slot || cache.size > 256) {
                    cache.clear(); cachedKeys = keys; cachedSlot = slot
                }
                val id = b64(data)
                if (id !in cache) cache[id] = BluetoothPresence.recognize(data, cachedKeys, slot)
                val match = cache[id] ?: return
                timeout.received(SystemClock.elapsedRealtime())
                if(match.peer.startsWith("pc/"))app.link.wifi.savedDesktopSeen(match.peer)
                val old = seen[match.peer]
                seen[match.peer] = Presence(match, SystemClock.elapsedRealtime() + match.maxAgeMs)
                if (old?.match?.looking != match.looking) {
                    Log.i(LOG, if (match.looking) "Recognized a saved sender over Bluetooth" else "Recognized a saved receiver over Bluetooth")
                    publish()
                }
            }
        }
        val filter = ScanFilter.Builder().setServiceData(service, byteArrayOf(BluetoothPresence.VERSION)).build()
        val ownerFilter=ScanFilter.Builder().setServiceData(service,byteArrayOf(0x80.toByte()),byteArrayOf(0x80.toByte())).build()
        val settings = ScanSettings.Builder().setScanMode(if(app.link.wifi.returningToDesktop)ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED).build()
        nextScan = SystemClock.elapsedRealtime() + 7000
        activeScan = callback
        try {
            scanner.startScan(listOf(filter,ownerFilter), settings, callback)
            while (currentCoroutineContext().isActive && adapter?.bluetoothLeScanner != null) {
                if (withTimeoutOrNull(3000) { failed.await() } != null) return
                val now = SystemClock.elapsedRealtime()
                if (seen.entries.removeAll { it.value.expires <= now }) publish()
                // Android can retire a successful registration without calling onScanFailed.
                // Re-register through the normal, rate-limited loop, only while discovery is enabled.
                if (timeout.expired(now)) {
                    renew = true
                    Log.d(LOG, "Renewing a silent saved-device scan")
                    return
                }
            }
        } finally {
            if (activeScan === callback) {
                activeScan = null
                if (!renew) { seen.clear(); publish() }
            }
            runCatching { scanner.stopScan(callback) }
        }
    }

    private suspend fun advertise() {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        val params = AdvertisingSetParameters.Builder().setLegacyMode(true).setConnectable(false)
            .setScannable(false).setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM).build()
        fun packet(index: Int): ByteArray {
            val current = keys.entries.toList()
            check(current.isNotEmpty())
            val (peer,key) = if(app.link.wifi.returningToDesktop) current.firstOrNull{it.key==readyDesktop} ?: current[index % current.size]
                else current[index % current.size]
            if(peer==readyDesktop && app.link.wifi.returningToDesktop && !app.sharing.fileRadioInUse)
                return app.link.wifi.ownerAcknowledgment ?: BluetoothPresence.desktopReturn(key,System.currentTimeMillis()/BluetoothPresence.READY_SLOT_MS)
            if (peer == readyDesktop && peer == app.link.wifi.authorizedDesktop && !app.sharing.fileRadioInUse)
                return if(app.link.wifi.joiningProvisioned) app.link.wifi.ownerAcknowledgment ?: BluetoothPresence.desktopJoin(key,System.currentTimeMillis()/BluetoothPresence.READY_SLOT_MS)
                else BluetoothPresence.desktopReady(key, System.currentTimeMillis() / BluetoothPresence.READY_SLOT_MS)
            val owner = if (peer.startsWith("pc/")) "paired-phone" else ShareKeys.publicKey
            return BluetoothPresence.beacon(key, owner, current.size, sender,
                System.currentTimeMillis() / BluetoothPresence.SLOT_MS)
        }
        fun data(bytes: ByteArray) = AdvertiseData.Builder().addServiceData(service, bytes).build()
        val started = CompletableDeferred<AdvertisingSet>()
        val failed = CompletableDeferred<Unit>()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                if (set != null && status == ADVERTISE_SUCCESS) started.complete(set)
                else started.completeExceptionally(IOException("Advertising failed ($status)"))
            }
            override fun onAdvertisingDataSet(set: AdvertisingSet?, status: Int) {
                if (status != ADVERTISE_SUCCESS) failed.complete(Unit)
            }
            override fun onAdvertisingSetStopped(set: AdvertisingSet?) { failed.complete(Unit) }
        }
        var index = 0
        var last = packet(index)
        try {
            advertiser.startAdvertisingSet(params, data(last), null, null, null, callback)
            val set = withTimeoutOrNull(6500) { started.await() } ?: throw IOException("Advertising timed out")
            Log.i(LOG, "Advertising for saved phones")
            while (currentCoroutineContext().isActive) {
                if (withTimeoutOrNull(BluetoothPresence.DWELL_MS) { failed.await(); true } == true || adapter?.bluetoothLeAdvertiser == null)
                    throw IOException("Advertising stopped")
                index = (index + 1) % keys.size.coerceAtLeast(1)
                val next = packet(index)
                if (!last.contentEquals(next)) { set.setAdvertisingData(data(next)); last = next }
            }
        } finally { runCatching { advertiser.stopAdvertisingSet(callback) } }
    }
}
