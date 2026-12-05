package dev.localworkbench.phonebridge

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest

internal object SocketStats {
    init { System.loadLibrary("transferstats") }
    external fun tcp(fd: Int): LongArray?
    external fun signalDbm(iface: String): Int
}

@Serializable data class TransferDiagnostics(
    val transport: String = "", val iface: String = "",
    val elapsedMs: Long = 0, val payloadBytes: Long = 0,
    val instantBps: Long? = null, val sustainedBps: Long? = null, val historyBps: List<Long> = emptyList(),
    val retransmissions: Long? = null, val rttUs: Long? = null, val jitterUs: Long? = null,
    val frequencyMhz: Int? = null, val rssiDbm: Int? = null,
    val readBps: Long? = null, val writeBps: Long? = null, val hashBps: Long? = null,
    val retries: Int = 0, val lastRetry: String = "",
    val batteryC: Double? = null, val thermal: Int? = null
)

internal data class DiagnosticRoute(val name: String = "", val iface: String = "", val mhz: Int? = null)
internal data class PhoneSensors(val frequency: Int?, val signal: Int?, val battery: Double?, val thermal: Int?)

internal fun activeWifiRoute(context: Context): DiagnosticRoute {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val network = cm.activeNetwork ?: return DiagnosticRoute()
    if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true)
        return DiagnosticRoute()
    return DiagnosticRoute("Active Wi-Fi", cm.getLinkProperties(network)?.interfaceName.orEmpty())
}

internal fun phoneSensors(context: Context, route: DiagnosticRoute): PhoneSensors {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION") // The default network can be different from the file socket’s P2P interface.
    val caps = if (route.iface.isBlank()) null else runCatching {
        cm.allNetworks.firstOrNull { cm.getLinkProperties(it)?.interfaceName == route.iface }?.let(cm::getNetworkCapabilities)
    }.getOrNull()
    val wifi = caps?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
    val info = wifi?.transportInfo as? WifiInfo
    val mhz = info?.frequency?.takeIf { it > 0 } ?: route.mhz
    val signal = listOf(info?.rssi, wifi?.signalStrength).firstOrNull { it != null && it in -126..-1 }
        ?: if (mhz != null && route.iface.isNotBlank()) SocketStats.signalDbm(route.iface).takeIf { it in -126..-1 } else null
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?.takeIf { it.hasExtra(BatteryManager.EXTRA_TEMPERATURE) }?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
    return PhoneSensors(mhz, signal, battery?.div(10.0), context.getSystemService(PowerManager::class.java).currentThermalStatus)
}

internal fun InputStream.readPayload(buffer: ByteArray, limit: Int, probe: TransferProbe?): Int =
    probe?.read(this, buffer, limit) ?: read(buffer, 0, limit)

internal fun MessageDigest.hashPayload(buffer: ByteArray, count: Int, probe: TransferProbe?) {
    if (probe == null) update(buffer, 0, count) else probe.hash(this, buffer, count)
}

/** Wall time with at least one local operation in flight, including overlapping HTTPS lanes. */
internal class WorkRate(private val clock: () -> Long = System::nanoTime) {
    private var bytes = 0L
    private var nanos = 0L
    private var active = 0
    private var since = 0L

    @Synchronized fun begin() {
        if (active++ == 0) since = clock()
    }

    @Synchronized fun end(count: Long) {
        if (count > 0) bytes += count
        if (--active == 0) nanos += clock() - since
    }

    @Synchronized fun prepared(count: Long, elapsed: Long) {
        if (count > 0 && elapsed > 0) { bytes += count; nanos += elapsed }
    }

    @Synchronized fun bps(): Long? {
        val duration = nanos + if (active > 0) clock() - since else 0
        return if (bytes > 0 && duration > 0) (bytes * 8e9 / duration).toLong() else null
    }
}

/** A single logical delivery, including its fallback connections. No packet contents or addresses are retained. */
class TransferProbe(private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }) : Closeable {
    private val reads = WorkRate()
    private val writes = WorkRate()
    private val hashes = WorkRate()
    private var started: Long? = null
    private var legBytes = 0L
    private var previousLegs = 0L
    private var lastMs = 0L
    private var lastBytes = 0L
    private val history = ArrayDeque<Long>()
    private var retries = 0
    private var lastRetry = ""
    @Volatile internal var route = DiagnosticRoute()
        private set
    private var sensors: PhoneSensors? = null
    private data class ProbeSocket(val fd: ParcelFileDescriptor, var previous: Long, var users: Int = 1)
    private val sockets = mutableMapOf<Socket, ProbeSocket>()
    private var retrans: Long? = null
    private var rtt: Long? = null
    private var variation: Long? = null
    private var closed = false

    @Synchronized fun route(name: String, iface: String = "", mhz: Int = 0) {
        val next = DiagnosticRoute(name, iface, mhz.takeIf { it > 0 })
        if (route == next) return
        route = next
        sensors = sensors?.copy(frequency = null, signal = null)
        rtt = null; variation = null
    }
    @Synchronized internal fun sensors(from: DiagnosticRoute, value: PhoneSensors) {
        if (!closed && route == from) sensors = value
    }
    @Synchronized fun startLeg() {
        if (started == null) { lastMs = nowMs(); started = lastMs }
        previousLegs += legBytes; legBytes = 0
    }
    @Synchronized fun count(n: Long) { legBytes = maxOf(legBytes, n) }
    @Synchronized fun retry(reason: String, count: Int = 1) { if (count > 0) { retries += count; lastRetry = reason } }
    fun read(input: InputStream, buf: ByteArray, max: Int): Int {
        reads.begin()
        var n = 0
        try {
            n = input.read(buf, 0, max)
            return n
        } finally { reads.end(n.toLong()) }
    }
    fun write(output: OutputStream, buf: ByteArray, n: Int) {
        writes.begin()
        var written = 0L
        try { output.write(buf, 0, n); written = n.toLong() }
        finally { writes.end(written) }
    }
    fun sync(work: () -> Unit) {
        writes.begin()
        try { work() } finally { writes.end(0) }
    }
    fun hash(digest: MessageDigest, buf: ByteArray, n: Int) {
        hashes.begin()
        var processed = 0L
        try { digest.update(buf, 0, n); processed = n.toLong() }
        finally { hashes.end(processed) }
    }
    fun preparedHash(bytes: Long, ns: Long) = hashes.prepared(bytes, ns)

    @Synchronized fun attach(socket: Socket): Closeable {
        val existing = sockets[socket]
        if (existing != null) existing.users++ else if (!closed) {
            val fd = runCatching { ParcelFileDescriptor.fromSocket(socket) }.getOrNull()
            if (fd != null) {
                val info = SocketStats.tcp(fd.fd)
                if (info == null) fd.close() else {
                    sockets[socket] = ProbeSocket(fd, info[0])
                    if (retrans == null) retrans = 0L
                    latency(info)
                }
            }
        }
        return Closeable { detach(socket) }
    }
    @Synchronized internal fun internetLatency(micros: Long) {
        if (closed || micros <= 0) return
        rtt?.let { previous ->
            val difference = kotlin.math.abs(micros - previous)
            variation = variation?.let { (it * 3 + difference) / 4 } ?: difference
        }
        rtt = micros
    }
    private fun latency(info: LongArray) {
        if (info[1] > 0) { rtt = info[1]; variation = info[2] }
    }
    private fun poll(s: ProbeSocket) {
        val info = SocketStats.tcp(s.fd.fd) ?: return
        retrans = (retrans ?: 0L) + ((info[0] - s.previous) and 0xffffffffL)
        s.previous = info[0]
        latency(info)
    }
    @Synchronized private fun detach(socket: Socket) {
        val s = sockets[socket] ?: return
        if (--s.users == 0) { poll(s); sockets.remove(socket); s.fd.close() }
    }
    @Synchronized override fun close() {
        closed = true
        sockets.values.forEach { poll(it); it.fd.close() }
        sockets.clear()
    }
    @Synchronized fun sample(): TransferDiagnostics {
        val now = nowMs()
        val elapsed = started?.let { (now - it).coerceAtLeast(0) } ?: 0
        val bytes = previousLegs + legBytes
        if (started != null && now > lastMs) {
            history.addLast((bytes - lastBytes) * 8000 / (now - lastMs))
            if (history.size > 60) history.removeFirst()
            lastMs = now; lastBytes = bytes
        }
        sockets.values.forEach(::poll)
        return TransferDiagnostics(route.name, route.iface, elapsed, bytes, history.lastOrNull(),
            if (elapsed > 0) bytes * 8000 / elapsed else null, history.toList(), retrans, rtt, variation,
            sensors?.frequency ?: route.mhz, sensors?.signal, reads.bps(), writes.bps(), hashes.bps(),
            retries, lastRetry, sensors?.battery, sensors?.thermal)
    }
}

internal fun TransferDiagnostics.bottleneck(): String {
    if (thermal != null && thermal >= PowerManager.THERMAL_STATUS_SEVERE) return "Thermal throttling · Android reports severe thermal pressure."
    if (retries >= 2) return "Connection recovery · $retries retries observed. Latest retry was $lastRetry."
    if (elapsedMs < 500 || payloadBytes < 64 * 1024) return "Insufficient sustained payload to estimate a limit."
    if ((retransmissions ?: 0) > 0 && (rssiDbm ?: 0) < -75)
        return "Wi-Fi link · weak signal coincided with TCP retransmissions."
    val payload = sustainedBps ?: return "Waiting for a payload rate."
    // The sender prepares its SHA-256 manifest before the payload clock starts.
    val inlineHash = hashBps.takeIf { writeBps != null }
    val slowest = listOf("Source reads" to readBps, "Destination writes" to writeBps, "SHA-256" to inlineHash)
        .mapNotNull { (label, rate) -> rate?.let { label to it } }.minByOrNull { it.second }
    if (payload > 0 && slowest != null && slowest.second <= payload * 1.5)
        return "${slowest.first} · measured processing speed is close to payload throughput."
    if ((retransmissions ?: 0) > 0 && (jitterUs ?: 0) > 10_000)
        return "Network path · retransmissions and elevated RTT variation."
    return "No dominant bottleneck identified from these samples."
}
