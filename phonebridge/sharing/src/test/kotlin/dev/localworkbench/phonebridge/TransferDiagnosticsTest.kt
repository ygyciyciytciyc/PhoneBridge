package dev.localworkbench.phonebridge

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class TransferDiagnosticsTest {
    @Test fun ratesIncludeStallsAndContinueAcrossTransportHandoffs() {
        var now = 200L
        val probe = TransferProbe { now }
        assertNull(probe.sample().instantBps)
        probe.startLeg()
        probe.count(2000)
        now += 500
        assertEquals(32_000L, probe.sample().instantBps)
        now += 500
        assertEquals(0L, probe.sample().instantBps)
        probe.retry("Internet handoff")
        probe.startLeg()
        probe.count(1000)
        now += 500
        val stats = probe.sample()
        assertEquals(3000L, stats.payloadBytes)
        assertEquals(16_000L, stats.instantBps)
        assertEquals(16_000L, stats.sustainedBps)
        assertEquals(listOf(32_000L, 0L, 16_000L), stats.historyBps)
        assertEquals(1, stats.retries)
        repeat(70) { now += 500; probe.sample() }
        assertEquals(60, probe.sample().historyBps.size)
    }

    @Test fun parallelIoCountsOverlappingWorkTimeOnce() {
        var now = 0L
        val rate = WorkRate { now }
        rate.begin()
        now = 10
        rate.begin()
        now = 20
        rate.end(100)
        now = 30
        rate.end(200)
        assertEquals(80_000_000_000L, rate.bps())
    }

    @Test fun workMetricsRequireActualWork() {
        val probe = TransferProbe { 0 }
        val buffer = ByteArray(32768)
        val empty = probe.sample()
        assertNull(empty.readBps)
        assertNull(empty.writeBps)
        assertNull(empty.hashBps)
        assertNull(empty.retransmissions)
        val n = probe.read(ByteArrayInputStream(buffer), buffer, buffer.size)
        probe.write(ByteArrayOutputStream(), buffer, n)
        probe.hash(MessageDigest.getInstance("SHA-256"), buffer, n)
        val measured = probe.sample()
        assertTrue(measured.readBps!! > 0 && measured.writeBps!! > 0 && measured.hashBps!! > 0)
        assertEquals(0L, measured.payloadBytes)
    }

    @Test fun routeChangesRejectLateSensorsAndResetLatency() {
        val probe = TransferProbe { 0 }
        probe.route("Wi-Fi Direct TCP", "p2p0", 5180)
        val previous = probe.route
        probe.route("WebRTC · mobile data", "cell0")
        probe.sensors(previous, PhoneSensors(5180, -66, 32.0, 0))
        probe.internetLatency(14_000)
        probe.internetLatency(20_000)
        val data = probe.sample()
        assertNull(data.frequencyMhz)
        assertNull(data.rssiDbm)
        assertEquals(20_000L, data.rttUs)
        assertEquals(6000L, data.jitterUs)
        probe.route("Bluetooth L2CAP")
        assertNull(probe.sample().rttUs)
    }

    @Test fun historicalRecordsAndEstimates() {
        val old = """{"id":"old","peer":"Peer","sending":true,"files":[]}"""
        assertNull(wire.decodeFromString<TransferDetails>(old).diagnostics)
        val normal = TransferDiagnostics(elapsedMs = 1000, payloadBytes = 100000, sustainedBps = 800000)
        assertTrue(normal.bottleneck().startsWith("No dominant"))
        assertTrue(normal.copy(hashBps = 600000).bottleneck().startsWith("No dominant"))
        assertTrue(normal.copy(hashBps = 600000, writeBps = 9000000).bottleneck().startsWith("SHA-256"))
        assertTrue(normal.copy(writeBps = 900000).bottleneck().startsWith("Destination writes"))
        assertTrue(normal.copy(retransmissions = 8, rssiDbm = -82).bottleneck().startsWith("Wi-Fi"))
        assertTrue(normal.copy(thermal = 3).bottleneck().startsWith("Thermal"))
        assertTrue(normal.copy(payloadBytes = 0).bottleneck().startsWith("Insufficient"))
        assertEquals(normal, wire.decodeFromString<TransferDiagnostics>(wire.encodeToString(normal)))
    }
}
