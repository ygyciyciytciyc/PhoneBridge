package dev.localworkbench.phonebridge

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable enum class TransferStage { CONNECTING, TRANSFERRING, COMPLETE, STOPPED }
@Serializable data class TransferDetails(
    val id: String, val peer: String, val sending: Boolean, val files: List<FileMeta>,
    val stage: TransferStage = TransferStage.CONNECTING, val bytes: Long = 0,
    val reusedBytes:Long=0, val skippedFiles:Int=0, val bitsPerSecond: Long = 0, val finishedAt: Long = 0, val message: String = "",
    val diagnostics: TransferDiagnostics? = null
) {
    val total get() = files.sumOf { it.size }
}

/** Counts application payload bits using elapsed time. The link's advertised PHY rate is unrelated. */
class PayloadRate(private val start: Long) {
    private var lastTime = start
    private var lastBytes = 0L
    fun sample(bytes: Long, now: Long): Long {
        val duration = (now - lastTime).coerceAtLeast(1)
        val rate = (bytes - lastBytes).coerceAtLeast(0) * 8000 / duration
        lastTime = now
        lastBytes = bytes
        return rate
    }
    fun average(bytes: Long, now: Long) = bytes * 8000 / (now - start).coerceAtLeast(1)
}
fun bitRateText(bps: Long): String {
    val (divisor, suffix) = when {
        bps >= 1_000_000_000 -> 1_000_000_000 to "Gbit/s"
        bps >= 1_000_000 -> 1_000_000 to "Mbit/s"
        bps >= 1_000 -> 1_000 to "kbit/s"
        else -> return "$bps bit/s"
    }
    return String.format(Locale.getDefault(), "%.1f %s", bps.toDouble() / divisor, suffix)
}
class TransferProgress(private val app: SharingApplication) {
    private val saved = app.getSharedPreferences("file-transfer-history", Context.MODE_PRIVATE)
    val recent = MutableStateFlow(runCatching {
        wire.decodeFromString<List<TransferDetails>>(saved.getString("recent", "[]") ?: "[]")
    }.getOrDefault(emptyList()))
    val current = MutableStateFlow<TransferDetails?>(null)
    private var ticker: Job? = null
    @Volatile var probe = TransferProbe()
        private set
    @Volatile private var counted = 0L

    fun begin(id: String, peer: String, sending: Boolean, files: List<FileMeta>) {
        // Bluetooth negotiation can hand the same delivery to the Wi-Fi engine.
        if (current.value?.let { it.id == id && it.finishedAt == 0L } == true) return
        ticker?.cancel()
        probe.close()
        val session = TransferProbe()
        probe = session
        counted = 0
        current.value = TransferDetails(id, peer, sending, files, diagnostics = session.sample())
        ticker = app.scope.launch {
            var lastRoute: DiagnosticRoute? = null
            var ticks = 0
            while (isActive && probe === session) {
                val route = session.route
                if (route != lastRoute || ticks++ % 4 == 0) {
                    val sensors = withContext(Dispatchers.IO) { phoneSensors(app, route) }
                    session.sensors(route, sensors)
                    lastRoute = route
                }
                val stats = session.sample()
                current.update { record ->
                    if (record?.id != id || record.finishedAt != 0L) record else
                        record.copy(bytes = counted + record.reusedBytes,
                            bitsPerSecond = stats.instantBps ?: 0, diagnostics = stats)
                }
                delay(500)
            }
        }
    }

    fun data(files: List<FileMeta>) {
        counted = 0
        probe.startLeg()
        current.update { it?.copy(files = files, stage = TransferStage.TRANSFERRING) }
    }

    fun reuse(plan: List<FileCursor>) {
        current.update { it?.copy(reusedBytes = plan.sumOf { cursor -> cursor.offset },
            skippedFiles = plan.count { cursor -> cursor.skip }) }
    }

    fun count(bytes: Long) {
        counted = bytes
        probe.count(bytes)
    }

    fun finish(success: Boolean, message: String) {
        ticker?.cancel()
        ticker = null
        val before = current.value ?: return
        if (before.finishedAt != 0L) return
        probe.close()
        val stats = probe.sample()
        val result = before.copy(stage = if (success) TransferStage.COMPLETE else TransferStage.STOPPED,
            bytes = counted + before.reusedBytes, bitsPerSecond = stats.sustainedBps ?: 0,
            finishedAt = System.currentTimeMillis(), message = message, diagnostics = stats)
        val rows = (listOf(result) + recent.value.filterNot { it.id == result.id }).take(24)
        saved.edit { putString("recent", wire.encodeToString(rows)) }
        recent.value = rows
        current.value = result
    }
}
