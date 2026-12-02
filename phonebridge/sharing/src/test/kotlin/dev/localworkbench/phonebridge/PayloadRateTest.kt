package dev.localworkbench.phonebridge
import org.junit.Assert.*
import org.junit.Test

class PayloadRateTest {
    @Test fun activeStalledAndFinalRatesUsePayloadBits() {
        val meter = PayloadRate(1000)
        assertEquals(1_600_000L, meter.sample(100_000, 1500))
        assertEquals(0L, meter.sample(100_000, 2000))
        assertEquals(800_000L, meter.sample(150_000, 2500))
        assertEquals(800_000L, meter.average(150_000, 2500))
        assertTrue(bitRateText(1_600_000).endsWith(" Mbit/s"))
        assertEquals("0 bit/s", bitRateText(0))
    }
}
