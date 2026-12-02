package dev.localworkbench.phonebridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PinnedTlsTest {
    @Test fun handsetAcceptsTheInvitedKeyAndRejectsADifferentPin() {
        val cert = HeldCertificate.Builder().commonName("PhoneBridge test peer").rsa2048().build()
        val credentials = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val executor = Executors.newSingleThreadExecutor()
        try {
            credentials.sslContext().serverSocketFactory.createServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { listener ->
                val job = executor.submit {
                    repeat(2) { index ->
                        val result=runCatching { listener.accept().use { socket ->
                            socket.soTimeout=5000
                            val input=socket.getInputStream().bufferedReader()
                            while(!input.readLine().isNullOrEmpty()) { /* drain HTTP request headers */ }
                            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                        } }
                        if(index==0) result.getOrThrow()
                    }
                }
                val request=Request.Builder().url("https://127.0.0.1:"+listener.localPort+"/").build()
                val good=BridgeSecurity.client(digest(cert.certificate.publicKey.encoded))
                try { good.newCall(request).execute().use { assertEquals("OK",it.body.string()) } }
                finally { good.connectionPool.evictAll(); good.dispatcher.executorService.shutdown() }
                val wrong=BridgeSecurity.client(digest(byteArrayOf(1,2,3)))
                try {
                    val failure=runCatching { wrong.newCall(request).execute().close() }.exceptionOrNull()
                    assertTrue("Wrong pin must fail during TLS",failure is SSLException)
                } finally { wrong.connectionPool.evictAll(); wrong.dispatcher.executorService.shutdown() }
                job.get(8,TimeUnit.SECONDS)
            }
        } finally { executor.shutdownNow() }
    }
}
