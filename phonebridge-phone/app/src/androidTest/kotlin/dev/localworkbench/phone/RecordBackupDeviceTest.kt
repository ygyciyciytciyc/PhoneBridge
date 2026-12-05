package dev.localworkbench.phone

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RecordBackupDeviceTest {
    @Test fun restoresOnlyDraftsAndRejectsMalformedCollectionAtomically() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val name="test-backup-"+UUID.randomUUID()
        val book=SmsNotebook(app,name)
        try {
            val draft=SmsDraft(recipients="+12025550101",body="Generated backup draft")
            book.save(draft)
            val backup=book.backup()
            book.save(draft.copy(body="New body"))
            val bad=JSONObject(backup.toString())
            bad.getJSONArray("drafts").put(JSONObject().put("id","invalid"))
            assertTrue(runCatching{book.restore(bad)}.isFailure)
            assertEquals("New body",book.last()?.body)
            book.restore(backup)
            assertEquals(draft,book.last())
            book.restore(JSONObject().put("drafts",JSONArray()).put("last",""))
            assertTrue(book.list().isEmpty())
        } finally {app.deleteSharedPreferences(name)}
    }
}
