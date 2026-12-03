package dev.localworkbench.phonebridge

import org.junit.Assert.*
import org.junit.Test

class BluetoothPresenceTest {
    @Test fun silentlyStoppedScanExpiresEvenAfterSleep() {
        val start = 10_000L
        val timeout = BluetoothScanTimeout(start)
        assertFalse(timeout.expired(start + 59_999))
        assertTrue(timeout.expired(start + 60_000))
        assertTrue(timeout.expired(start + 12 * 60 * 60_000))
    }

    @Test fun pairedAdvertisementsKeepAWorkingScanRegistered() {
        val timeout = BluetoothScanTimeout(0)
        for (now in 59_000L..590_000L step 59_000L) {
            assertFalse(timeout.expired(now))
            timeout.received(now)
        }
        assertFalse(timeout.expired(649_999))
        assertTrue(timeout.expired(650_000))
    }

    private val saved = ByteArray(32) { it.toByte() }
    private val other = ByteArray(32) { (it + 1).toByte() }
    private val peers = mapOf("other phone" to other, "my receiver" to saved)

    @Test fun desktopAndAndroidUseTheSameAdvertisementFormat() {
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        assertEquals("0100430d85df485634db", hex(BluetoothPresence.beacon(saved, "pc/example", 1, false, 12345)))
        assertEquals("018128efa63a5f02b60f", hex(BluetoothPresence.beacon(saved, "paired-phone", 2, true, 12345)))
    }

    @Test fun recognizesEverySavedPeerAndKeepsOffersOnWifi() {
        for ((peer, key) in peers) {
            val packet = BluetoothPresence.beacon(key, peer, 80, false, 40)
            assertEquals(10, packet.size)
            val found = requireNotNull(BluetoothPresence.recognize(packet, peers, 41))
            assertEquals(peer, found.peer)
            assertFalse(found.looking)
            assertTrue(found.maxAgeMs > 80 * BluetoothPresence.DWELL_MS)
            assertTrue(BluetoothPresence.acceptsSalt(key, peer, found.salt, 40))
            assertFalse(BluetoothPresence.acceptsSalt(other, "unrelated", found.salt, 40))
            assertNull(BluetoothPresence.recognize(packet, peers - peer, 40))
            assertNull(BluetoothPresence.recognize(packet, peers, 43))
        }
    }

    @Test fun cannotChangeWhoIsSearchingOrReflectOwnBeacon() {
        val packet = BluetoothPresence.beacon(saved, "my receiver", 1, true, 18)
        assertTrue(requireNotNull(BluetoothPresence.recognize(packet, peers, 18)).looking)
        assertNull(BluetoothPresence.recognize(packet, mapOf("my sender" to saved), 18))
        assertNull(BluetoothPresence.recognize(packet.copyOf().apply { this[1] = 0 }, peers, 18))
        assertNull(BluetoothPresence.recognize(packet.copyOf(9), peers, 18))
        assertFalse(packet.contentEquals(BluetoothPresence.beacon(saved, "my receiver", 1, true, 19)))
    }

    @Test fun desktopAuthorizationHasItsOwnKeyedTenSecondBeacon() {
        val key=ByteArray(32){it.toByte()}
        assertEquals("0300ce72f3ef8fe8058a",BluetoothPresence.desktopJoin(key,123456).hexShare())
        val owner="899e1d8f66bc82f37ae1".chunked(2).map{it.toInt(16).toByte()}.toByteArray()
        assertEquals("05002ca80c74cd654446",BluetoothPresence.ownerAck(key,owner).hexShare())
        assertEquals(BluetoothPresence.OwnerWindow(2462,123456,false),BluetoothPresence.ownerWindow(key,owner,123454))
        assertNull(BluetoothPresence.ownerWindow(other,owner,123456));assertNull(BluetoothPresence.ownerWindow(key,owner,123459))
        assertNull(BluetoothPresence.ownerWindow(key,owner.copyOf().apply{this[1]=(this[1]+1).toByte()},123456))
        val live="a99e7b351c9b00642e82".chunked(2).map{it.toInt(16).toByte()}.toByteArray()
        assertEquals(BluetoothPresence.OwnerWindow(2462,123456,true),BluetoothPresence.ownerWindow(key,live,123456))
        assertNull(BluetoothPresence.ownerWindow(key,owner.copyOf().apply{this[0]=live[0]},123456))
        assertEquals("0200d3100cf0e3b442a7",BluetoothPresence.desktopReady(key,123456).hexShare())
        assertFalse(BluetoothPresence.desktopReady(key,123455).contentEquals(BluetoothPresence.desktopReady(key,123456)))
        assertNull(BluetoothPresence.recognize(BluetoothPresence.desktopReady(key,123456), mapOf("paired-phone" to key),123456))
    }
}
