package dev.localworkbench.phonebridge

import java.security.MessageDigest

/** Only a mutually saved phone can recognize a beacon. The Wi-Fi offer and acknowledgment stay on Wi-Fi. */
internal object BluetoothPresence {
    const val SLOT_MS = 180_000L
    const val DWELL_MS = 1800L
    const val VERSION: Byte = 1
    const val READY_SLOT_MS = 10_000L

    fun desktopReady(key: ByteArray, slot: Long): ByteArray =
        byteArrayOf(2, 0) + ShareKeys.mac(key, "ble/desktop-ready/$slot").copyOf(8)

    private fun hint(key: ByteArray, owner: String, flags: Int, slot: Long) =
        ShareKeys.mac(key, "ble/near/$owner/$flags/$slot").copyOf(8)

    fun beacon(key: ByteArray, owner: String, peers: Int, looking: Boolean, slot: Long): ByteArray {
        require(peers > 0)
        val cycle = Integer.SIZE - Integer.numberOfLeadingZeros(peers - 1)
        val flags = cycle or (if (looking) 0x80 else 0)
        return byteArrayOf(VERSION, flags.toByte()) + hint(key, owner, flags, slot)
    }

    private fun wifiSalt(key: ByteArray, owner: String, slot: Long) =
        b64(ShareKeys.mac(key, "ble/wifi-presence/$owner/$slot").copyOf(12))

    fun acceptsSalt(key: ByteArray, owner: String, salt: String, slot: Long) =
        (slot - 1..slot + 1).any { ShareKeys.matches(salt, wifiSalt(key, owner, it)) }

    data class Match(val peer: String, val looking: Boolean, val salt: String, val maxAgeMs: Long)

    fun recognize(packet: ByteArray, keys: Map<String, ByteArray>, slot: Long): Match? {
        if (packet.size != 10 || packet[0] != VERSION) return null
        val flags = packet[1].toInt() and 255
        val cycle = flags and 0x7f
        if (cycle > 31) return null
        val tag = packet.copyOfRange(2, packet.size)
        for ((owner, key) in keys) {
            for (window in slot - 1..slot + 1) {
                if (MessageDigest.isEqual(tag, hint(key, owner, flags, window))) {
                    val maxAge = maxOf(24_000L, (1L shl cycle) * DWELL_MS * 2 + 6000L)
                    return Match(owner, flags and 0x80 != 0, wifiSalt(key, owner, window), maxAge)
                }
            }
        }
        return null
    }
}
