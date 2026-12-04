package dev.localworkbench.phonebridge.webcam

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.*
import android.os.Looper
import android.util.Base64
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

/** A session may borrow an existing P2P group. Only remove a group created by this instance. */
@SuppressLint("MissingPermission")
internal class DirectGroup(ctx: Context) : AutoCloseable {
    private val manager = requireNotNull(ctx.getSystemService(WifiP2pManager::class.java)) { "Wi-Fi Direct is unavailable." }
    private val channel = requireNotNull(manager.initialize(ctx, Looper.getMainLooper(), null))
    private var ours: String? = null
    private var closed = false

    private suspend fun current(): WifiP2pGroup? = suspendCancellableCoroutine { cont ->
        manager.requestGroupInfo(channel) { if (cont.isActive) cont.resume(it) }
    }
    suspend fun prepare(code: String): DirectRoute = withTimeout(18000) {
        val name = groupName(code)
        val initial = current()
        if (initial == null) {
            val config = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(proof(code, "wifi").take(32))
                .enablePersistentMode(false).build()
            ours = name
            suspendCancellableCoroutine<Unit> { c ->
                manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { if (c.isActive) c.resume(Unit) }
                    override fun onFailure(reason: Int) {
                        if (c.isActive) c.resumeWith(Result.failure(IllegalStateException("Android could not start Wi-Fi Direct ($reason). Check that Wi-Fi is on.")))
                    }
                })
            }
        }
        var route: DirectRoute? = null
        while (route == null) {
            val g = current()
            if (g != null && (initial != null || g.networkName == name)) {
                val iface = g.getInterface()
                val ip = NetworkInterface.getByName(iface)?.inetAddresses?.asSequence()
                    ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                if (ip != null && g.networkName.startsWith("DIRECT-")) {
                    route = DirectRoute(iface, ip, g.networkName, if (g.isGroupOwner) g.passphrase.orEmpty() else "", g.isGroupOwner)
                }
            }
            if (route == null) delay(200)
        }
        route
    }
    override fun close() {
        if (closed) return
        closed = true
        val name = ours
        if (name == null) { channel.close(); return }
        manager.requestGroupInfo(channel) { group ->
            if (group?.networkName != name || !group.isGroupOwner) channel.close()
            else manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = channel.close()
                override fun onFailure(reason: Int) = channel.close()
            })
        }
    }
}
