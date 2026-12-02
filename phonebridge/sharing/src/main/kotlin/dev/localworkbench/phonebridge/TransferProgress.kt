package dev.localworkbench.phonebridge

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable enum class TransferStage { CONNECTING, TRANSFERRING, COMPLETE, STOPPED }
@Serializable data class TransferDetails(
    val id: String, val peer: String, val sending: Boolean, val files: List<FileMeta>,
    val stage: TransferStage = TransferStage.CONNECTING, val bytes: Long = 0,
    val reusedBytes:Long=0, val skippedFiles:Int=0, val bitsPerSecond: Long = 0, val finishedAt: Long = 0, val message: String = ""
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
    private var rate: PayloadRate? = null
    @Volatile private var counted = 0L

    fun begin(id: String, peer: String, sending: Boolean, files: List<FileMeta>) {
        ticker?.cancel()
        rate = null; counted = 0
        current.value = TransferDetails(id, peer, sending, files)
    }
    fun data(files: List<FileMeta>) {
        val start = SystemClock.elapsedRealtime()
        counted = 0L // Each transport starts at its newly verified receiver offset.
        rate = PayloadRate(start)
        current.update { it?.copy(files = files, stage = TransferStage.TRANSFERRING) }
        ticker?.cancel()
        ticker = app.scope.launch {
            while (isActive) {
                delay(500)
                val bytes = counted
                val speed = rate?.sample(bytes, SystemClock.elapsedRealtime()) ?: 0
                current.update { it?.copy(bytes = bytes + it.reusedBytes, bitsPerSecond = speed) }
            }
        }
    }
    fun reuse(plan:List<FileCursor>) { current.update { it?.copy(reusedBytes=plan.sumOf{c->c.offset},skippedFiles=plan.count{c->c.skip}) } }
    fun count(bytes: Long) { counted = bytes }
    fun finish(success: Boolean, message: String) {
        ticker?.cancel(); ticker = null
        val before = current.value ?: return
        val result = before.copy(stage = if (success) TransferStage.COMPLETE else TransferStage.STOPPED,
            bytes = counted + before.reusedBytes, bitsPerSecond = rate?.average(counted, SystemClock.elapsedRealtime()) ?: 0L,
            finishedAt = System.currentTimeMillis(), message = message)
        current.value = result
        val rows = (listOf(result) + recent.value.filterNot { it.id == result.id }).take(24)
        recent.value = rows
        saved.edit().putString("recent", wire.encodeToString(rows)).apply()
    }
}
