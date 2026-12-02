package dev.localworkbench.phonebridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareTlsTest {
    @Test fun physicalKeystoreCanServePinnedTls() {
        val (context,pin)=ShareKeys.tls
        val loopback=InetAddress.getLoopbackAddress()
        val executor=Executors.newSingleThreadExecutor()
        try {
            (context.serverSocketFactory.createServerSocket() as SSLServerSocket).use { server ->
                server.bind(InetSocketAddress(loopback,0))
                val responder=executor.submit {
                    (server.accept() as SSLSocket).use { peer ->
                        try {
                            peer.soTimeout=5000
                            peer.startHandshake()
                            peer.outputStream.write(91)
                        } catch(e:Exception) {
                            android.util.Log.e("PhoneBridgeFiles","TLS self-test server",e)
                            throw e
                        }
                    }
                }
                (BridgeSecurity.client(pin).sslSocketFactory.createSocket(loopback,server.localPort) as SSLSocket).use { client ->
                    client.soTimeout=5000
                    client.startHandshake()
                    assertEquals(pin,digest((client.session.peerCertificates.first() as X509Certificate).publicKey.encoded))
                    assertEquals(91,client.inputStream.read())
                }
                responder.get(7,TimeUnit.SECONDS)
            }
        } finally { executor.shutdownNow() }
    }
}
