package dev.localworkbench.phonebridge.webcam

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.*
import android.os.Looper
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal fun randomHex(bytes: Int) = ByteArray(bytes).also { SecureRandom().nextBytes(it) }.hex()
internal fun proof(code: String, text: String): String = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(code.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "HmacSHA256"))
    doFinal(("PhoneBridge Webcam v1\n" + text).toByteArray()).hex()
}
internal fun groupName(code: String): String {
    val tag = proof(code, "ssid").take(14).uppercase()
    return "DIRECT-" + tag.take(2) + "-PBCAM" + tag.drop(2)
}
internal data class DirectRoute(val iface: String, val ip: Inet4Address, val ssid: String, val pass: String, val owner: Boolean) {
    fun invitation(code: String): String {
        val data = JSONObject().put("v",1).put("code",code).put("ip",ip.hostAddress).put("ssid",ssid).put("pass",pass)
        return "PBW1." + Base64.encodeToString(data.toString().toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
    }
}

/** Track our own group across process death. Other applications can keep using their groups. */
@SuppressLint("MissingPermission")
internal class DirectGroup(ctx: Context) {
    private val manager = requireNotNull(ctx.getSystemService(WifiP2pManager::class.java)) { "Wi-Fi Direct is unavailable." }
    private val channel = requireNotNull(manager.initialize(ctx, Looper.getMainLooper(), null))
    private val ownership = ctx.getSharedPreferences("webcam-direct", Context.MODE_PRIVATE)
    private var ours: String? = null

    private suspend fun current(): WifiP2pGroup? = suspendCancellableCoroutine { cont ->
        manager.requestGroupInfo(channel) { if (cont.isActive) cont.resume(it) }
    }

    private suspend fun remove(name: String): Boolean {
        val group = current() ?: return false
        if (!group.isGroupOwner || group.networkName != name) return false
        val accepted = suspendCancellableCoroutine { cont ->
            manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (cont.isActive) cont.resume(true) }
                override fun onFailure(reason: Int) { if (cont.isActive) cont.resume(false) }
            })
        }
        if (accepted) {
            while (current()?.networkName == name) delay(100)
        }
        return accepted || current()?.networkName != name
    }

    suspend fun prepare(code: String): DirectRoute = withTimeout(20000) {
        val name = groupName(code)
        var initial = current()
        if (initial?.isGroupOwner == true && initial.clientList.isEmpty() &&
            initial.networkName == ownership.getString("owned", null)) {
            check(remove(initial.networkName)) { "Android could not release the previous webcam session." }
            initial = current()
        }
        if (initial == null) {
            val config = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(proof(code, "wifi").take(32))
                .enablePersistentMode(false).build()
            ours = name
            // Only the public SSID is retained. The one-time code and group password stay in memory.
            ownership.edit { putString("owned", name) }
            suspendCancellableCoroutine<Unit> { cont ->
                manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { if (cont.isActive) cont.resume(Unit) }
                    override fun onFailure(reason: Int) {
                        if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException(
                            "Android could not start Wi-Fi Direct ($reason). Check that Wi-Fi is on.")))
                    }
                })
            }
        }
        var route: DirectRoute? = null
        while (route == null) {
            val group = current()
            if (group != null && (initial != null || group.networkName == name)) {
                val iface = group.getInterface()
                val ip = NetworkInterface.getByName(iface)?.inetAddresses?.asSequence()
                    ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                if (ip != null && group.networkName.startsWith("DIRECT-")) {
                    route = DirectRoute(iface, ip, group.networkName,
                        if (group.isGroupOwner) group.passphrase.orEmpty() else "", group.isGroupOwner)
                }
            }
            if (route == null) delay(200)
        }
        route
    }

    suspend fun release() {
        val name = ours
        try {
            if (name != null && withTimeoutOrNull(4500) { remove(name) } == true &&
                ownership.getString("owned", null) == name) {
                ownership.edit { remove("owned") }
            }
        } finally {
            channel.close()
        }
    }
}
