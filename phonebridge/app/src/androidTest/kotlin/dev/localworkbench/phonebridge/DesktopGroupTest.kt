package dev.localworkbench.phonebridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesktopGroupTest {
    @Test fun selectedRadioReachesThePairedDialer() {
        val desktop = InstrumentationRegistry.getArguments().getString("p2pDesktop").orEmpty()
        assumeTrue("Requires the selected workstation on Wi-Fi Direct", desktop.isNotBlank())
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Bridge
        runBlocking {
            withTimeout(10000) { app.prefs.first { it.enabled && it.active.isNotEmpty() } }
            withContext(Dispatchers.Main) { app.link.start(); app.link.wifi.discover() }
            if (app.link.wifi.route == null) {
                val peers = withTimeout(45000) { app.link.wifi.peers.first { list -> list.any { it.deviceAddress.equals(desktop, true) } } }
                withContext(Dispatchers.Main) { app.link.wifi.connect(peers.first { it.deviceAddress.equals(desktop, true) }) }
            }
            withTimeout(100000) { app.link.ui.first { it.authenticated } }
            val group = requireNotNull(app.link.wifi.route)
            assertFalse(group.owner)
            assertEquals(DirectWifi.HOST, group.host.hostAddress)
            withTimeout(15000) { app.localDialer.ready.first { it } }
            assertEquals("accepted", withContext(Dispatchers.Main) { app.localDialer.execute(Frame("device.dialer.probe")) })
            assertTrue(app.link.authenticated)
        }
    }
}
