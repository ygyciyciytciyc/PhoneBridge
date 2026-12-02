package dev.localworkbench.phonebridge

import java.net.InetAddress
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun directLinkNeedsFreshAuthenticatedHeartbeat() {
        assertEquals(Route.CONNECTED, PresenceManager.direct(true, 0))
        assertEquals(Route.CONNECTED, PresenceManager.direct(true, 15_000))
        for (age in listOf(null, -1L, 15_001L)) assertEquals(Route.DISCONNECTED, PresenceManager.direct(true, age))
        assertEquals(Route.DISCONNECTED, PresenceManager.direct(false, 0))
    }
    @Test fun directNetworkAcceptsOnlyAssignedClientsOnTheExactSubnet() {
        for (i in 2..6) assertTrue(DirectWifi.clientAddress("10.77.42.$i", 29))
        for (ip in listOf("10.77.42.0", "10.77.42.1", "10.77.42.7", "192.168.1.2"))
            assertFalse(DirectWifi.clientAddress(ip, 29))
        assertFalse(DirectWifi.clientAddress("10.77.42.2", 24))
    }
    @Test fun generationReflectsTheNegotiatedRadioAndBand() {
        assertEquals("Wi-Fi 6", DirectWifi.generation(android.net.wifi.ScanResult.WIFI_STANDARD_11AX, 5180))
        assertEquals("Wi-Fi 6E", DirectWifi.generation(android.net.wifi.ScanResult.WIFI_STANDARD_11AX, 5975))
        assertEquals("Wi-Fi 7", DirectWifi.generation(android.net.wifi.ScanResult.WIFI_STANDARD_11BE, 5180))
        assertEquals("Wi-Fi 7", DirectWifi.generation(android.net.wifi.ScanResult.WIFI_STANDARD_11BE, 5975))
    }
    @Test fun envelopeRequiresIdentityVersionAndTime() {
        val f=Frame("device.status.request",ts=100000)
        assertEquals(f,ProtocolManager.decode(wire.encodeToString(f),100100))
        val fileOffer=f.copy(type="share.p2pOffer")
        assertEquals(fileOffer,ProtocolManager.decode(wire.encodeToString(fileOffer),100100))
        val fields=wire.encodeToJsonElement(f).jsonObject
        for(k in listOf("id","v","type","ts","payload")) assertTrue(runCatching { ProtocolManager.decode(JsonObject(fields-k).toString(),100100) }.isFailure)
        assertTrue(runCatching { ProtocolManager.decode(wire.encodeToString(f.copy(v=2)),100100) }.isFailure)
    }
    @Test fun staleAndFutureFramesFail() {
        val f=Frame("call.dial",ts=50000)
        for(now in listOf(100L,100000L)) assertTrue(runCatching {ProtocolManager.decode(wire.encodeToString(f),now)}.isFailure)
    }
    @Test fun invitationAddressesMustBeLocal() {
        assertTrue(localAddress(InetAddress.getByName("192.168.1.3")))
        assertFalse(localAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(localAddress(InetAddress.getLoopbackAddress()))
    }
}
