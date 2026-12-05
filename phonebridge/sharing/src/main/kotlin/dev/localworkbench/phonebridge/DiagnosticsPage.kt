package dev.localworkbench.phonebridge

import android.os.PowerManager
import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private fun decimal(n: Double) = String.format(Locale.getDefault(), "%.1f", n)
private fun micros(us: Long?) = us?.let { decimal(it / 1000.0) + " ms" }
private fun ioRate(bps: Long?) = bps?.let { decimal(it / (8.0 * 1024 * 1024)) + " MiB/s" }
private fun thermalText(state: Int?) = when (state) {
    PowerManager.THERMAL_STATUS_NONE -> "Normal"
    PowerManager.THERMAL_STATUS_LIGHT -> "Light"
    PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
    PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
    PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
    PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
    else -> null
}

@Composable private fun MetricsCard(title: String, body: @Composable ColumnScope.() -> Unit) {
    Panel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = ShareInk, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            body()
        }
    }
}

@Composable private fun Metric(label: String, reading: String?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = ShareMuted, style = MaterialTheme.typography.bodyMedium)
        Text(reading ?: "Unavailable", color = if (reading == null) ShareMuted else ShareInk,
            fontFamily = FontFamily.Monospace, fontSize = 14.sp)
    }
}

@Composable private fun RatePlot(history: List<Long>) {
    if (history.size < 2) return
    val peak = history.max()
    val scale = peak.coerceAtLeast(1)
    Canvas(Modifier.fillMaxWidth().height(54.dp).semantics {
        contentDescription = "Recent payload throughput, peak " + bitRateText(peak)
    }) {
        val low = size.height - 2.dp.toPx()
        val height = low - 2.dp.toPx()
        for (fraction in listOf(0f, .5f, 1f)) {
            val y = low - fraction * height
            drawLine(ShareEdge, Offset(0f, y), Offset(size.width, y))
        }
        val path = Path()
        history.forEachIndexed { i, rate ->
            val x = i * size.width / history.lastIndex
            val y = low - (rate.toDouble() / scale).toFloat() * height
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, ShareAccent, style = Stroke(width = 2.dp.toPx()))
    }
    Text("Recent peak  " + bitRateText(peak), color = ShareMuted, fontSize = 12.sp)
}

@Composable internal fun DiagnosticsPage(app: SharingApplication, record: TransferDetails?, link: Link, resumed: Boolean) {
    val stats = record?.diagnostics
    val idle = record == null
    val route = if (idle && link.authenticated) app.link.wifi.route else null
    val connection by produceState<TransferDiagnostics?>(null, idle, resumed, route, link.authenticated) {
        value = null
        if (idle && resumed) {
            TransferProbe().use { monitor ->
                app.link.observeDesktopTransfer(monitor)
                while (true) {
                    value = withContext(Dispatchers.IO) {
                        val path = route?.let { DiagnosticRoute("Desktop Wi-Fi Direct", it.iface,
                            it.mhz.takeIf { hz -> hz > 0 } ?: app.link.wifi.frequency.takeIf { hz -> hz > 0 }) }
                            ?: activeWifiRoute(app)
                        monitor.route(path.name, path.iface, path.mhz ?: 0)
                        monitor.sensors(monitor.route, phoneSensors(app, path))
                        monitor.sample()
                    }
                    delay(2000)
                }
            }
        }
    }
    val device = stats ?: connection
    val title = when {
        record == null -> "No active transfer"
        record.finishedAt == 0L -> if (record.sending) "Sending to " + record.peer else "Receiving from " + record.peer
        record.stage == TransferStage.COMPLETE -> "Completed transfer"
        else -> "Stopped transfer"
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        if (record != null && record.finishedAt != 0L) {
            Text(record.peer + " · " + DateFormat.getDateTimeInstance().format(Date(record.finishedAt)), color = ShareMuted)
        }
        if (record != null && stats == null) {
            Text("This transfer predates recorded diagnostics.", color = ShareMuted)
            return@Column
        }
        if (stats != null) {
            MetricsCard("Payload throughput") {
                Metric(if (record.finishedAt == 0L) "Instantaneous" else "Last interval", stats.instantBps?.let(::bitRateText))
                Metric("Sustained average", stats.sustainedBps?.let(::bitRateText))
                RatePlot(stats.historyBps)
                Metric("Payload transferred", Formatter.formatShortFileSize(app, stats.payloadBytes))
                Metric("Elapsed", decimal(stats.elapsedMs / 1000.0) + " s")
            }
            MetricsCard("Transfer connection") {
                Metric("Transport", stats.transport.ifBlank { null })
                Metric("Interface", stats.iface.ifBlank { null })
                Metric("Round-trip latency", micros(stats.rttUs))
                Metric("Jitter · RTT variation", micros(stats.jitterUs))
                Metric("TCP retransmissions", stats.retransmissions?.toString())
                Metric("Transfer retries", stats.retries.toString())
                if (stats.lastRetry.isNotBlank()) Metric("Latest retry", stats.lastRetry)
            }
        }
        if (idle) MetricsCard("Desktop connection") {
            Metric("Link", if (link.authenticated) "Connected" else link.state)
            Metric("Heartbeat latency", link.latency?.let { "$it ms" })
            Metric("Heartbeat jitter", link.jitter?.let { decimal(it) + " ms" })
            if (route != null) {
                Metric("TCP round-trip latency", micros(connection?.rttUs))
                Metric("TCP jitter", micros(connection?.jitterUs))
                Metric("TCP retransmissions", connection?.retransmissions?.toString())
                Text("Retransmissions are counted while this dashboard is open.", color = ShareMuted, fontSize = 12.sp)
            }
        }
        MetricsCard("Radio and temperature") {
            if (idle && device?.iface?.isNotBlank() == true) Metric(device.transport, device.iface)
            Metric("Wi-Fi frequency", device?.frequencyMhz?.let { "$it MHz" })
            Metric("Wi-Fi signal strength", device?.rssiDbm?.let { "$it dBm" })
            Metric("Battery temperature", device?.batteryC?.let { decimal(it) + " °C" })
            Metric("Thermal pressure", thermalText(device?.thermal))
        }
        if (stats != null) {
            MetricsCard("Local storage and hashing") {
                Metric("Disk read", ioRate(stats.readBps))
                Metric("Disk write", ioRate(stats.writeBps))
                Metric("SHA-256", ioRate(stats.hashBps))
            }
            MetricsCard("Estimated bottleneck") { Text(stats.bottleneck(), color = ShareInk) }
        } else Text("Payload and storage measurements appear when a transfer starts.", color = ShareMuted)
        Spacer(Modifier.height(4.dp))
    }
}
