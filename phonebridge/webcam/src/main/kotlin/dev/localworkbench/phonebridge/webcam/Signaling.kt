package dev.localworkbench.phonebridge.webcam

import kotlinx.coroutines.*
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

internal const val SIGNAL_PORT = 41947

/** The one-time code authenticates the actual TLS certificate and both nonces before any SDP or capture. */
internal class Signaling(private val route: DirectRoute, private val code: String) : AutoCloseable {
    private val identity = HeldCertificate.Builder().commonName("PhoneBridge Webcam").duration(1, TimeUnit.DAYS).build()
    private val pin = MessageDigest.getInstance("SHA-256").digest(identity.certificate.encoded).hex()
    private val store = KeyStore.getInstance("PKCS12").apply {
        load(null); setKeyEntry("webcam", identity.keyPair.private, charArrayOf(), arrayOf(identity.certificate))
    }
    private val server = SSLContext.getInstance("TLS").run {
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, charArrayOf()) }
        init(km.keyManagers, null, null)
        (serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            reuseAddress = true
            bind(InetSocketAddress(route.ip, SIGNAL_PORT), 2); soTimeout = 900
        }
    }
    @Volatile private var client: SSLSocket? = null
    @Volatile private var closed = false
    private lateinit var input: DataInputStream
    private lateinit var output: DataOutputStream

    suspend fun authenticate(): String {
        while (currentCoroutineContext().isActive && !closed) {
            val s = try { server.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
            client = s
            try {
                require(s.localAddress == route.ip && s.inetAddress is Inet4Address && s.inetAddress.isSiteLocalAddress)
                s.soTimeout = 5000
                s.startHandshake()
                input = DataInputStream(s.inputStream)
                output = DataOutputStream(s.outputStream)
                val hello = read().getString("hello")
                require(hello.matches(Regex("[0-9a-f]{32}")))
                val nonce = randomHex(16)
                val challenge = "\n$pin\n$hello\n$nonce"
                send(JSONObject().put("nonce", nonce).put("proof", proof(code, "phone" + challenge)))
                val incoming = read().getString("proof")
                require(MessageDigest.isEqual(incoming.toByteArray(), proof(code, "desktop" + challenge).toByteArray()))
                s.soTimeout = 25000
                return requireNotNull(s.inetAddress.hostAddress)
            } catch (e: Exception) {
                s.close(); client = null
                if (closed) throw CancellationException()
            }
        }
        throw CancellationException()
    }
    fun send(o: JSONObject) {
        val bytes = o.toString().toByteArray()
        require(bytes.size in 1..98304)
        output.writeInt(bytes.size); output.write(bytes); output.flush()
    }
    fun read(): JSONObject {
        val length = input.readInt()
        require(length in 1..98304)
        return JSONObject(ByteArray(length).also(input::readFully).decodeToString())
    }
    override fun close() {
        closed = true
        runCatching { server.close() }; runCatching { client?.close() }
    }
}
