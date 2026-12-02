package dev.localworkbench.phonebridge

import android.content.ContentUris
import android.net.Uri
import android.util.Log
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Optional two-direction test using only a uniquely named fixture sent by the paired desktop. */
@RunWith(AndroidJUnit4::class)
class DesktopFilesTest {
    @Test fun pairedFilesKeepTheDesktopCallGroup() {
        val args = InstrumentationRegistry.getArguments()
        val name = args.getString("p2pFile").orEmpty()
        assumeTrue(name.matches(Regex("PB-P2P-[0-9a-f]{32}\\.bin")))
        val duringCall = args.getString("duringSimCall") == "true"
        val expected = requireNotNull(args.getString("p2pSha"))
        require(expected.matches(Regex("[0-9a-f]{64}")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Bridge
        val resolver = app.contentResolver
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        fun received(): Uri? = resolver.query(downloads, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
            arrayOf(name, "Download/PhoneBridge/"), null)?.use {
            if (it.moveToFirst()) ContentUris.withAppendedId(downloads,it.getLong(0)) else null
        }
        runBlocking {
            withTimeout(10000) { app.prefs.first { it.enabled && it.active.isNotEmpty() } }
            withContext(Dispatchers.Main) { app.link.start() }
            withTimeout(100000) { app.link.ui.first { it.authenticated } }
            val initialGroup = requireNotNull(app.link.wifi.route)
            val lost = async(start=CoroutineStart.UNDISPATCHED) { app.link.ui.first { !it.authenticated } }
            withTimeout(15000) { app.localDialer.ready.first { it } }
            Log.i("PhoneBridgeFileTest", "Ready " + name)
            val callId = if (duringCall) withTimeout(240000) {
                val calls = app.calls.live.first { rows -> rows.values.any { it.provider == "cellular" && it.state == Phase.ACTIVE } }
                calls.values.first { it.provider == "cellular" && it.state == Phase.ACTIVE }.id
            } else null
            val uri = withTimeout(90000) {
                var file = received()
                while (file == null) { delay(300); file=received() }
                file
            }
            val bytes = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
            assertEquals(expected, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
            try {
                withTimeout(10000) { app.sharing.ui.first { !it.busy } }
                withContext(Dispatchers.Main) { app.sharing.select(listOf(uri)) }
                withTimeout(10000) { app.sharing.ui.first { it.files.singleOrNull()?.name == name && !it.preparing } }
                assertTrue("The staged selection must be ready to send", app.sharing.readyToSend())
                assertTrue("The phone must still be authenticated", app.link.authenticated)
                val commitAck = java.io.File(app.cacheDir, name + ".confirmed")
                withTimeout(15000) { while (!commitAck.exists()) delay(100) }
                commitAck.delete()
                withContext(Dispatchers.Main) { app.sharing.sendDesktop() }
                val result = withTimeoutOrNull(135000) {
                    app.sharing.ui.first { state ->
                        !state.busy && state.status != "Offering the files over Wi-Fi Direct…"
                    }
                } ?: error("File handoff did not complete: " + app.sharing.ui.value.status)

                assertEquals(result.status,"Sent 1 file",result.status)
                assertEquals("Wi-Fi client",result.role)
                assertEquals(bytes.size.toLong(),result.bytes)
                assertEquals(initialGroup, app.link.wifi.route)
                assertTrue(app.link.authenticated)
                assertFalse("The call connection dropped during the transfer", lost.isCompleted)
                if (callId != null) {
                    assertEquals(Phase.ACTIVE, app.calls.live.value[callId]?.state)
                    Log.i("PhoneBridgeFileTest", "In-call transfer verified " + name)
                    withTimeout(240000) { app.calls.live.first { callId !in it } }
                }
            } finally { lost.cancel(); resolver.delete(uri,null,null) }
        }
    }
}
