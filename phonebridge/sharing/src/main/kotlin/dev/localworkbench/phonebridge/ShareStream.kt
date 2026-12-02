package dev.localworkbench.phonebridge

import android.content.Context
import kotlinx.coroutines.*
import java.io.*
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import javax.net.ssl.*

/** The sender listens on its direct group address. The receiver opens a pinned TLS connection. */
object ShareStream {
    private const val MAGIC=0x50424631
    private fun header(out:DataOutputStream,text:String) {
        val data=text.toByteArray(); require(data.size in 1..65536);out.writeInt(data.size);out.write(data);out.flush()
    }
    private fun header(input:DataInputStream):String {
        val n=input.readInt();require(n in 1..65536);return ByteArray(n).also(input::readFully).decodeToString()
    }
    suspend fun send(route:ShareRoute,g:ShareGrant,sources:List<ShareSource>,started:(List<FileMeta>)->Unit,progress:(Long)->Unit,interrupt:(Closeable)->Unit) = withContext(Dispatchers.IO) {
        val server=ShareKeys.tls.first.serverSocketFactory.createServerSocket() as SSLServerSocket
        interrupt(server)
        server.use {
            server.reuseAddress=true; server.bind(InetSocketAddress(route.local,g.port)); server.soTimeout=1500
            val deadline=android.os.SystemClock.elapsedRealtime()+85_000
            var served=false
            while(!served && android.os.SystemClock.elapsedRealtime()<deadline) {
                currentCoroutineContext().ensureActive()
                val socket=try { server.accept() as SSLSocket } catch(_:SocketTimeoutException){continue}
                socket.use { peer ->
                    if (!route.owner && peer.inetAddress != route.host) return@use
                    interrupt(peer)
                    try {
                        peer.soTimeout=4000
                        val input=DataInputStream(BufferedInputStream(peer.inputStream))
                        val output=DataOutputStream(BufferedOutputStream(peer.outputStream,128*1024))
                        val authorized=runCatching { peer.startHandshake(); input.readInt()==MAGIC && ShareKeys.matches(header(input),g.token) }.onFailure { if(it is SSLException)android.util.Log.w("PhoneBridgeFiles","Server TLS: "+it.message?.take(220)) }.getOrDefault(false)
                        if(!authorized)return@use
                        peer.soTimeout=30_000
                        val files = sources.map { it.meta }
                        header(output,wire.encodeToString(files))
                        withContext(Dispatchers.Main.immediate) { started(files) }
                        var count=0L
                        val buffer=ByteArray(128*1024)
                        for(source in sources) source.file.inputStream().use { file ->
                            while(true) {
                                currentCoroutineContext().ensureActive()
                                val n=file.read(buffer);if(n<0)break
                                output.write(buffer,0,n);count+=n;progress(count)
                            }
                        }
                        output.flush()
                        require(header(input)=="saved/"+g.id) { "Receiver did not confirm the files" }
                        served=true
                    } finally { interrupt(server) }
                }
            }
            check(served) { "Receiver did not join the sender’s Wi-Fi group" }
        }
    }
    suspend fun receive(ctx:Context,route:ShareRoute,g:ShareGrant,started:(List<FileMeta>)->Unit,progress:(Long)->Unit,interrupt:(Closeable)->Unit):List<FileMeta> = withContext(Dispatchers.IO) {
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,auth:String)=throw java.security.cert.CertificateException()
            override fun checkServerTrusted(chain:Array<X509Certificate>,auth:String) {
                val leaf=chain.firstOrNull() ?: throw java.security.cert.CertificateException()
                if(digest(leaf.publicKey.encoded)!=g.pin)throw java.security.cert.CertificateException("Sharing key changed")
            }
        }
        val ssl=SSLContext.getInstance("TLS").apply { init(null,arrayOf(trust),null) }
        var socket:Socket?=null
        withTimeout(28_000) {
            while(socket==null) {
                val candidate=Socket();interrupt(candidate)
                try { candidate.bind(InetSocketAddress(route.local,0));candidate.connect(InetSocketAddress(route.host,g.port),1800);socket=candidate }
                catch(e:IOException) { candidate.close();delay(300) }
            }
        }
        socket!!.use { raw ->
            (ssl.socketFactory.createSocket(raw,route.host.hostAddress,g.port,true) as SSLSocket).use { peer ->
                interrupt(peer);peer.soTimeout=30_000;peer.startHandshake()
                val input=DataInputStream(BufferedInputStream(peer.inputStream,128*1024))
                val output=DataOutputStream(BufferedOutputStream(peer.outputStream))
                output.writeInt(MAGIC);header(output,g.token)
                val files=wire.decodeFromString<List<FileMeta>>(header(input))
                ShareDownloads(ctx,files).use { downloads ->
                    withContext(Dispatchers.Main.immediate) { started(files) }
                    var count=0L;val buffer=ByteArray(128*1024)
                    for(file in files) {
                        var left=file.size
                        while(left>0) {
                            currentCoroutineContext().ensureActive()
                            val n=input.read(buffer,0,minOf(left,buffer.size.toLong()).toInt())
                            if(n<0)throw EOFException()
                            downloads.write(buffer,n);left-=n;count+=n;progress(count)
                        }
                        downloads.finish(file.hash)
                    }
                    downloads.commit()
                    header(output,"saved/"+g.id)
                }
                files
            }
        }
    }
}
