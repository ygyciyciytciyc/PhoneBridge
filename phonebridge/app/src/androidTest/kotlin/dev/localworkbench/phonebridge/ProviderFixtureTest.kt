package dev.localworkbench.phonebridge

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog.Calls
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderFixtureTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Bridge
    private class Fixtures : ContentProvider() {
        var deleted = false
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("read only")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("read only")
        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, columns: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
            MatrixCursor(columns!!).apply {
                when (uri) {
                    Phone.CONTENT_URI -> if (!deleted) {
                        addRow(arrayOf<Any?>(7, "+1 (202) 555-0123", Phone.TYPE_MOBILE, null))
                        addRow(arrayOf<Any?>(7, "+1 202 555 0145", Phone.TYPE_WORK, null))
                    }
                    Contacts.CONTENT_URI -> if (!deleted) addRow(arrayOf<Any?>(7, "fixture", "Sample Contact", 1,
                        "content://fixture/thumb", "content://fixture/tone", 123L))
                    Calls.CONTENT_URI -> {
                        addRow(arrayOf<Any?>(1, "+12025550123", Calls.PRESENTATION_ALLOWED, "Sample Contact", Calls.MISSED_TYPE, 1000, 0, "slot-1"))
                        addRow(arrayOf<Any?>(2, "private-fixture", Calls.PRESENTATION_RESTRICTED, "private-name", Calls.REJECTED_TYPE, 2000, 0, null))
                    }
                    else -> error("Unexpected URI")
                }
            }
    }
    @Test fun contactsPreserveFormattingMultipleNumbersPhotosAndDeletion() = runBlocking {
        val provider = Fixtures()
        val manager = ContactSyncManager(app, ContentResolver.wrap(provider))
        val rows = manager.rows { uri, _, kind ->
            assertEquals("contact-photo", kind); assertEquals("content://fixture/thumb", uri.toString()); "test-photo-hash"
        }
        val contact = rows.getValue("7")
        val numbers = contact.getValue("numbers").jsonArray
        assertEquals(2, numbers.size)
        assertEquals("+1 (202) 555-0123", numbers.first().jsonObject.s("raw"))
        assertEquals("+12025550123", numbers.first().jsonObject.s("normalized"))
        assertTrue(contact.b("favorite")); assertEquals("test-photo-hash", contact.s("photo"))
        assertEquals("content://fixture/tone", contact.s("ringtone"))
        provider.deleted = true
        assertTrue(manager.rows { _, _, _ -> error("Unexpected photo") }.isEmpty())
    }
    @Test fun historyKeepsSimAndCallTypeButOmitsRestrictedCallerIdentity() {
        val rows = CallHistorySyncManager(app, ContentResolver.wrap(Fixtures())).readSystem()
        assertEquals("missed", rows.getValue("android-1").s("type"))
        assertEquals("slot-1", rows.getValue("android-1").s("sim"))
        assertEquals("rejected", rows.getValue("android-2").s("type"))
        assertFalse("number" in rows.getValue("android-2")); assertFalse("name" in rows.getValue("android-2"))
    }
    @Test fun callStyleAndExplicitProviderActionsDetermineVoipControls() {
        val note=android.app.Notification.Builder(app,"test-only").setSmallIcon(R.drawable.ic_device).build()
        val voip=VoipCallManager(app)
        val action=android.app.Notification.Action.Builder(null,"Answer",null).build()
        assertEquals("call.answer",voip.kind(action))
        assertNull(voip.kind(android.app.Notification.Action.Builder(null,"Open app",null).build()))
        assertNull(voip.phase(note,emptyList()))
        note.extras.putInt(android.app.Notification.EXTRA_CALL_TYPE,android.app.Notification.CallStyle.CALL_TYPE_INCOMING)
        assertEquals(Phase.INCOMING,voip.phase(note,listOf("call.answer")))
        note.extras.putInt(android.app.Notification.EXTRA_CALL_TYPE,android.app.Notification.CallStyle.CALL_TYPE_ONGOING)
        assertEquals(Phase.ACTIVE,voip.phase(note,emptyList()))
    }
}
