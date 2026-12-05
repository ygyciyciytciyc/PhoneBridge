package dev.localworkbench.phonebridge.share

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import android.content.ContentUris
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class TransferDiagnosticsDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun openLiveDashboardAndInspectARecordedTransfer(): Unit = runBlocking {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as SharingApplication
        val progress = app.sharing.transfers
        val original = progress.current.value
        val recent = progress.recent.value
        check(original == null || original.finishedAt != 0L)
        val digest = InstrumentationRegistry.getArguments().getString("diagnosticsFixtureHash")
        val record = if (digest == null) TransferDetails("diagnostic-ui", "Fixture receiver", true,
            listOf(FileMeta("PB-diagnostics-ui.bin", 1024, "application/octet-stream")),
            stage=TransferStage.COMPLETE, finishedAt=System.currentTimeMillis(), diagnostics=TransferDiagnostics(payloadBytes=1024))
        else recent.first { row -> row.files.any { it.name.startsWith("PB") && it.hash == digest } }
        var activity: ShareExperienceActivity? = null
        fun find(label: String): SemanticsNodeInteraction {
            val matcher = hasText(label) or hasContentDescription(label)
            compose.waitUntil(12000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
            return compose.onAllNodes(matcher).onFirst()
        }
        fun tap(label: String) { find(label).performClick() }
        fun capture(name: String) {
            if (digest == null) return
            ins.runOnMainSync { check(activity?.resumed == true && activity?.window?.decorView?.isShown == true) }
            val shot = compose.onRoot().captureToImage().asAndroidBitmap()
            app.cacheDir.resolve(name).outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG,100,it)) }
        }
        try {
            progress.recent.value = listOf(record)
            progress.current.value = null
            activity = ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java)
                .setAction("dev.localworkbench.phonebridge.TRANSFERS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
            tap("Diagnostics")
            find("No active transfer")
            find("Battery temperature")
            tap("Back")
            tap(record.files.first().name)
            find("Transfer complete")
            tap("Diagnostics")
            find("Payload throughput").assertIsDisplayed()
            find("Sustained average")
            capture("diagnostics-transfer.png")
            find("Estimated bottleneck").performScrollTo().assertIsDisplayed()
            compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
            if (digest == null) find("Insufficient sustained payload to estimate a limit.").assertIsDisplayed()
            find("SHA-256").assertIsDisplayed()
            capture("diagnostics-storage.png")
            tap("Back")
            find("Transfer complete")
        } finally {
            ins.runOnMainSync { activity?.finish(); progress.current.value=original; progress.recent.value=recent }
        }
    }

    @Test fun pinnedTlsReportsSocketStorageAndHashOnBothEnds() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SharingApplication
        val host = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, host).use { it.localPort }
        val grant = ShareKeys.grant(ShareKeys.randomBytes(32)).copy(port = port, version = 2)
        val name = "PB-diag-" + UUID.randomUUID() + ".bin"
        val source = app.cacheDir.resolve(name)
        val random = java.util.Random(UUID.randomUUID().leastSignificantBits)
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        val sender = TransferProbe()
        val receiver = TransferProbe()
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try {
            source.outputStream().use { out ->
                repeat(32) { random.nextBytes(buffer); sender.hash(hash, buffer, buffer.size); out.write(buffer) }
            }
            val meta = FileMeta(name, source.length(), "application/octet-stream", hash.digest().hexShare())
            val route = ShareRoute(true, "lo", host, host)
            withTimeout(25_000) {
                val rx = async(Dispatchers.IO) {
                    ShareStream.receive(app, route.copy(owner=false), grant, { receiver.startLeg() }, receiver::count, probe=receiver) {}
                }
                // Start the receiver first so at least one real TCP connection attempt is refused.
                withTimeout(5000) { while(receiver.sample().retries == 0) delay(20) }
                ShareStream.send(route, grant, listOf(ShareSource(meta, source)), { sender.startLeg() }, sender::count, probe=sender) {}
                assertEquals(listOf(meta), rx.await())
                assertEquals("TCP reconnect", receiver.sample().lastRetry)
            }
            for (probe in listOf(sender, receiver)) {
                probe.close()
                val stats = probe.sample()
                assertEquals(source.length(), stats.payloadBytes)
                assertTrue(requireNotNull(stats.sustainedBps) > 0)
                assertNotNull("Kernel retransmissions on " + (if(probe===sender)"sender" else "receiver"), stats.retransmissions)
                assertTrue(requireNotNull(stats.rttUs) > 0)
                assertNotNull(stats.jitterUs)
                assertTrue(requireNotNull(stats.hashBps) > 0)
                if (probe === sender) assertTrue(requireNotNull(stats.readBps) > 0)
                else assertTrue(requireNotNull(stats.writeBps) > 0)
            }
            val resolver = app.contentResolver
            resolver.query(collection, arrayOf("_id"), "_display_name=? AND owner_package_name=?", arrayOf(name,app.packageName), null)!!.use {
                assertTrue(it.moveToFirst())
                val saved = ContentUris.withAppendedId(collection,it.getLong(0))
                val actual = MessageDigest.getInstance("SHA-256")
                resolver.openInputStream(saved)!!.use { stream ->
                    while(true) { val n=stream.read(buffer); if(n<0)break; actual.update(buffer,0,n) }
                }
                assertEquals(meta.hash,actual.digest().hexShare())
            }
        } finally {
            sender.close()
            receiver.close()
            source.delete()
            app.contentResolver.delete(collection,"_display_name=? AND owner_package_name=?",arrayOf(name,app.packageName))
        }
        Unit
    }
}
