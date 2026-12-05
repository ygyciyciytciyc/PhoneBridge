package dev.localworkbench.phonebridge

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalDialerTest {
    @Test fun signedDialerAcknowledgesProbeAndRejectsAnExpiredCall() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pairedDialer") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var bridge: Bridge
            scenario.onActivity { bridge = it.app }
            runBlocking {
                withContext(Dispatchers.Main.immediate) {
                    val prefs = bridge.loadedPrefs()
                    check(prefs.enabled && prefs.calls && prefs.desktopMode) { "Enable paired desktop call integration for this fixture" }
                    bridge.link.start(prefs.active)
                    if (!bridge.link.authenticated) bridge.link.wifi.requestSavedDesktop(prefs.active)
                    withTimeout(150_000) { bridge.link.ui.first { it.authenticated } }
                    withTimeout(45_000) { bridge.localDialer.ready.first { it } }
                    assertEquals("accepted", bridge.localDialer.execute(Frame("device.dialer.probe")))
                    val stale = Frame("call.mute", obj("callId" to UUID.randomUUID().toString(), "muted" to true))
                    assertEquals("Call has ended", bridge.localDialer.execute(stale))
                }
            }
        }
    }
}
