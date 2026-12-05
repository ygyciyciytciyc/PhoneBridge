package dev.localworkbench.phonebridge

import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.InetAddress
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import javax.net.ssl.*
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
fun digest(bytes: ByteArray): String = b64(MessageDigest.getInstance("SHA-256").digest(bytes))
fun localAddress(address: InetAddress) = address.isSiteLocalAddress || address.isLinkLocalAddress ||
    (address is java.net.Inet6Address && address.address[0].toInt() and 0xfe == 0xfc)
data class Invitation(val peer: Peer, val secret: String) {
    companion object {
        fun parse(text: String): Invitation {
            require(text.length <= 1024)
            val u = Uri.parse(text.trim())
            require(u.scheme == "phonebridge" && u.host == "pair" && u.getQueryParameter("v") == "1")
            fun value(k: String) = u.getQueryParameter(k) ?: error("Incomplete invitation")
            val id = value("id")
            require(UUID.fromString(id).toString() == id)
            val host = value("host")
            require(host.matches(Regex("[0-9.]{7,15}|[a-fA-F0-9:]{2,45}")) && localAddress(InetAddress.getByName(host)))
            val port = value("port").toInt()
            val pin = value("pin"); val secret = value("key")
            require(port in 1..65535 && listOf(pin,secret).all { it.matches(Regex("[A-Za-z0-9_-]{43}")) })
            val ssid=u.getQueryParameter("group").orEmpty()
            val pass=u.getQueryParameter("passphrase").orEmpty()
            if(ssid.isNotEmpty() || pass.isNotEmpty())require(host==DirectWifi.HOST && ssid.matches(Regex("DIRECT-[a-zA-Z0-9]{2}[^\\p{Cntrl}]*")) &&
                ssid.toByteArray().size<=32 && pass.matches(Regex("[ -~]{8,63}")))
            return Invitation(Peer(id, value("name").take(60),host,port,pin,groupName=ssid,groupPassphrase=pass),secret)
        }
    }
}

object BridgeSecurity {
    private const val ALIAS = "phonebridge.sign.v1"
    private const val FILES_TLS = "phonebridge.files.tls.v1"
    @Synchronized private fun key(alias:String=ALIAS): KeyStore.PrivateKeyEntry {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(alias)) {
            // Conscrypt hashes the handshake transcript before it asks Keystore to sign.
            val spec=KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            if(alias==FILES_TLS)spec.setDigests(KeyProperties.DIGEST_NONE,KeyProperties.DIGEST_SHA256)
            else spec.setDigests(KeyProperties.DIGEST_SHA256)
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,"AndroidKeyStore").apply {
                initialize(spec.build())
            }.generateKeyPair()
        }
        return ks.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }
    fun sharingTls(): Pair<SSLContext,String> {
        val entry=key(FILES_TLS)
        val manager=object : X509ExtendedKeyManager() {
            override fun getClientAliases(type:String?,issuers:Array<out java.security.Principal>?)=null
            override fun chooseClientAlias(types:Array<out String>?,issuers:Array<out java.security.Principal>?,socket:java.net.Socket?)=null
            override fun getServerAliases(type:String?,issuers:Array<out java.security.Principal>?)=if(type=="EC") arrayOf(FILES_TLS) else null
            override fun chooseServerAlias(type:String?,issuers:Array<out java.security.Principal>?,socket:java.net.Socket?)=if(type=="EC") FILES_TLS else null
            override fun chooseEngineServerAlias(type:String?,issuers:Array<out java.security.Principal>?,engine:SSLEngine?)=if(type=="EC") FILES_TLS else null
            override fun getCertificateChain(alias:String?)=if(alias==FILES_TLS) arrayOf(entry.certificate as X509Certificate) else null
            override fun getPrivateKey(alias:String?)=if(alias==FILES_TLS) entry.privateKey else null
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(manager),null,null) } to digest(entry.certificate.publicKey.encoded)
    }
    fun proof(peer: Peer, challenge: String, token: String?): kotlinx.serialization.json.JsonObject {
        require(challenge.matches(Regex("[A-Za-z0-9_-]{43}")))
        val k = key()
        val pub = b64(k.certificate.publicKey.encoded)
        val signed = Signature.getInstance("SHA256withECDSA").run {
            initSign(k.privateKey); update("PhoneBridge/1\n${peer.id}\n$challenge\n$pub".toByteArray()); b64(sign())
        }
        return obj("desktop" to peer.id,"publicKey" to pub,"signature" to signed,"invite" to token)
    }
    fun client(pin: String, sockets: javax.net.SocketFactory = javax.net.SocketFactory.getDefault()): OkHttpClient {
        fun matches(cert: X509Certificate?) = cert != null &&
            MessageDigest.isEqual(digest(cert.publicKey.encoded).toByteArray(), pin.toByteArray())
        val trust = object: X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) { throw CertificateException("Client certificates unsupported") }
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                val cert = chain.firstOrNull() ?: throw CertificateException("Missing certificate")
                cert.checkValidity()
                if (!matches(cert)) throw CertificateException("Desktop key mismatch")
            }
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null,arrayOf(trust),null) }
        return OkHttpClient.Builder().socketFactory(sockets).sslSocketFactory(ctx.socketFactory,trust)
            .hostnameVerifier { _, session -> matches(session.peerCertificates.firstOrNull() as? X509Certificate) }
            .followRedirects(false).followSslRedirects(false).proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS).pingInterval(10,TimeUnit.SECONDS).build()
    }
}
