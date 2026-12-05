package dev.localworkbench.phonebridge.share

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PinnedBackupTest {
    @Test fun selectiveRestorePreservesOrdinaryEntriesAndHonorsExpiry() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val name="backup-fixture-"+UUID.randomUUID()
        var now=1000L
        val history=ClipboardHistory(ctx,name){now}
        try {
            val ordinary=requireNotNull(history.remember(ClipboardContent("Generated ordinary clip"),0))
            val pin=requireNotNull(history.remember(ClipboardContent("Generated pinned clip"),1))
            history.edit(pin,pin=true)
            val archive=history.pinnedBackup()
            assertEquals(1,archive.size)
            history.edit(pin)
            history.restorePinned(archive)
            assertEquals("Generated pinned clip",history.list().single {it.pinned}.title)
            assertTrue(history.contains(ordinary))
            assertTrue(runCatching{history.restorePinned(JsonArray(listOf(JsonObject(emptyMap()))))}.isFailure)
            assertEquals(1,history.pinnedBackup().size)
            val temporary=requireNotNull(history.remember(ClipboardContent("Generated expiring ordinary clip"),1))
            val permanent=requireNotNull(history.remember(ClipboardContent("Generated permanent pin"),0))
            history.edit(permanent,pin=true)
            val mixed=history.pinnedBackup()
            now+=61000
            history.restorePinned(mixed)
            assertEquals("Generated permanent pin",history.list().single{it.pinned}.title)
            assertFalse(history.contains(temporary))
            assertTrue(history.contains(ordinary))
        } finally {
            history.close()
            android.database.sqlite.SQLiteDatabase.deleteDatabase(File(ctx.noBackupFilesDir,name))
        }
    }
}
