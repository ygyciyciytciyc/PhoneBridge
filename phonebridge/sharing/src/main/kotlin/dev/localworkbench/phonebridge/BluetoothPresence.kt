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

    fun desktopJoin(key:ByteArray,slot:Long):ByteArray =
        byteArrayOf(3,0) + ShareKeys.mac(key,"ble/desktop-join/$slot").copyOf(8)

    fun desktopReturn(key:ByteArray,slot:Long) = byteArrayOf(6,0) + ShareKeys.mac(key,"ble/desktop-return/$slot").copyOf(8)

    fun ownerAck(key:ByteArray,announcement:ByteArray)=byteArrayOf(5,0)+
        ShareKeys.mac(key,"ble/desktop-owner-ack/"+b64(announcement)).copyOf(8)
    data class OwnerWindow(val frequency:Int,val slot:Long,val live:Boolean,val phoneHosts:Boolean=false,val returning:Boolean=false)
    fun ownerWindow(key:ByteArray,data:ByteArray,slot:Long):OwnerWindow? {
        if(data.size!=10)return null
        val kind=data[0].toInt() and 0xe0
        if(kind!=0x80 && kind!=0xa0 && kind!=0xc0 && kind!=0xe0)return null
        val live=kind==0xa0
        val phoneHosts=kind==0xc0
        val frequency=(data[0].toInt() and 0x1f)*256+(data[1].toInt() and 255)
        if(frequency!=0 && frequency !in 2412..7125)return null
        val returning=kind==0xe0
        val phase=if(returning)"desktop-return-arm" else if(phoneHosts)"phone-host" else if(live)"desktop-on-air" else "desktop-owner"
        val tag=data.copyOfRange(2,10)
        val verified=(slot-1..slot+(if(live || phoneHosts)1 else 2)).firstOrNull { s->
            MessageDigest.isEqual(tag,ShareKeys.mac(key,"ble/$phase/$s/$frequency").copyOf(8))
        } ?: return null
        return OwnerWindow(frequency,verified,live,phoneHosts,returning)
    }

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
