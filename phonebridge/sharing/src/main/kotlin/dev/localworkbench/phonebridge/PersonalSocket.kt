package dev.localworkbench.phonebridge

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.*
import java.net.*
import java.security.cert.X509Certificate
import javax.net.ssl.*

/** A single typed request and reply on the direct-group interface. The grant authenticates the client. */
internal object PersonalSocket {
    private const val MAGIC = 0x50425032
    private fun read(input: DataInputStream, limit:Int=96_000): String {
        val n=input.readInt()
        require(n in 1..limit)
        return ByteArray(n).also(input::readFully).decodeToString(throwOnInvalidSequence=true)
    }
    private fun write(output: DataOutputStream, text: String, limit:Int=96_000) {
        val bytes=text.toByteArray()
        require(bytes.size in 1..limit)
        output.writeInt(bytes.size); output.write(bytes); output.flush()
    }

    suspend fun exchange(route: ShareRoute, grant: ShareGrant, owner: Boolean, mode: PersonalMode,
                         track: (Closeable)->Unit, request: suspend ()->JsonObject,
                         respond: suspend (JsonObject)->JsonObject, tick: suspend (JsonObject?)->JsonObject): JsonObject = withContext(Dispatchers.IO) {
        suspend fun talk(peer: SSLSocket): JsonObject = peer.use {
            track(peer); peer.soTimeout=65_000; peer.startHandshake()
            val input=DataInputStream(BufferedInputStream(peer.inputStream))
            val output=DataOutputStream(BufferedOutputStream(peer.outputStream))
            val limit=if(mode.setting==PersonalMode.CLIP)ClipboardContent.MAX_WIRE else 96_000
            val result=if (owner) {
                require(input.readInt()==MAGIC && ShareKeys.matches(read(input),grant.token) && read(input)==mode.name)
                write(output,withContext(Dispatchers.Main.immediate) { request() }.toString(),limit)
                wire.parseToJsonElement(read(input,limit)).jsonObject
            } else {
                output.writeInt(MAGIC); write(output,grant.token); write(output,mode.name)
                val incoming=wire.parseToJsonElement(read(input,limit)).jsonObject
                val result=withContext(Dispatchers.Main.immediate) { respond(incoming) }
                write(output,result.toString())
                result
            }
            if(mode==PersonalMode.SYNC && result.b("ok")) {
                peer.soTimeout=8000
                suspend fun next(message:JsonObject?)=withContext(Dispatchers.Main.immediate) { tick(message) }
                fun packet()=wire.parseToJsonElement(read(input,limit)).jsonObject
                if(owner) {
                    var received:JsonObject?=null
                    while(currentCoroutineContext().isActive) { write(output,next(received).toString(),limit);received=packet();delay(500) }
                } else while(currentCoroutineContext().isActive) { val msg=packet();write(output,next(msg).toString(),limit) }
            }
            result
        }
        if (owner) {
            (ShareKeys.tls.first.serverSocketFactory.createServerSocket() as SSLServerSocket).use { server ->
                track(server); server.reuseAddress=true; server.bind(InetSocketAddress(route.local,grant.port))
                server.soTimeout=45_000
                talk(server.accept() as SSLSocket)
            }
        } else {
            val trust=object : X509TrustManager {
                override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
                override fun checkClientTrusted(chain:Array<X509Certificate>,auth:String) { throw java.security.cert.CertificateException() }
                override fun checkServerTrusted(chain:Array<X509Certificate>,auth:String) {
                    if(chain.firstOrNull()?.publicKey?.encoded?.let(::digest)!=grant.pin)
                        throw java.security.cert.CertificateException("Sharing identity changed")
                }
            }
            val tls=SSLContext.getInstance("TLS").apply { init(null,arrayOf(trust),null) }
            val raw=withTimeout(35_000) {
                var ready: Socket?=null
                while(ready==null) {
                    val socket=Socket(); track(socket)
                    try { socket.bind(InetSocketAddress(route.local,0)); socket.connect(InetSocketAddress(route.host,grant.port),1500); ready=socket }
                    catch(e:IOException) { socket.close(); delay(250) }
                }
                ready
            }
            raw.use { talk(tls.socketFactory.createSocket(it,route.host.hostAddress,grant.port,true) as SSLSocket) }
        }
    }
}
