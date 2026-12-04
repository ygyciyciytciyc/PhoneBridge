package dev.localworkbench.phonebridge

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog.Calls
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.provider.ContactsContract.CommonDataKinds.StructuredName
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
                        addRow(arrayOf<Any?>(7, "+1 (202) 555-0123", Phone.TYPE_MOBILE, null, 11))
                        addRow(arrayOf<Any?>(7, "+1 202 555 0145", Phone.TYPE_WORK, null, 12))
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
    private class WritableContact : ContentProvider() {
        var name = "Journal Fixture"
        var number = "+12025550123"
        var readOnly = false
        var version = 123L
        var changes = 0
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("Unexpected insert")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("Unexpected delete")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            require(args?.first() == "7" && selection?.contains("is_read_only") == true)
            when (uri.lastPathSegment) {
                "11" -> { require(args.last() == number); number = values!!.getAsString(Phone.NUMBER) }
                "13" -> name = values!!.getAsString(StructuredName.DISPLAY_NAME)
                else -> error("Wrong data row")
            }
            changes++
            return 1
        }
        override fun query(uri: Uri, columns: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
            MatrixCursor(columns!!).apply {
                val row: Map<String,Any> = when {
                    uri.pathSegments.first() == "contacts" -> mapOf(Contacts.LOOKUP_KEY to "fixture", Contacts.CONTACT_LAST_UPDATED_TIMESTAMP to version)
                    uri.pathSegments.first() == "raw_contacts" -> mapOf(RawContacts.CONTACT_ID to 7L, RawContacts.RAW_CONTACT_IS_READ_ONLY to if (readOnly) 1 else 0)
                    uri == Data.CONTENT_URI -> mapOf(Data._ID to 13L,Data.RAW_CONTACT_ID to 9L,StructuredName.DISPLAY_NAME to name)
                    uri.lastPathSegment == "11" -> mapOf(Data.RAW_CONTACT_ID to 9L)
                    else -> error("Unexpected fixture query")
                }
                addRow(columns.map(row::getValue).toTypedArray())
            }
    }
    @Test fun desktopEditsOnlySelectedContactAndRejectsStaleOrReadOnlyRows() {
        val provider = WritableContact()
        val manager = ContactSyncManager(app, ContentResolver.wrap(provider))
        val payload = obj("id" to "7","lookup" to "fixture","dataId" to "11","updatedAt" to 123L,
            "originalName" to provider.name,"originalNumber" to provider.number,"name" to "Renamed Fixture","number" to "+12025550124")
        provider.version = 124
        assertTrue(runCatching { manager.edit(payload) }.isFailure)
        provider.version = 123; provider.readOnly = true
        assertTrue(runCatching { manager.edit(payload) }.isFailure)
        assertEquals(0, provider.changes)
        provider.readOnly = false
        manager.edit(payload)
        assertEquals("Renamed Fixture",provider.name)
        assertEquals("+12025550124",provider.number)
        assertEquals(2,provider.changes)
    }

    @Test fun signedSmsDraftOpensTheInstalledDialerAndKeepsItsPayload() {
        val composer = DesktopSmsDraft(app)
        val id = java.util.UUID.randomUUID().toString()
        val payload = obj("recipients" to "+12025550194, +12025550195","body" to "Fictional message · 今日")
        val intent = composer.intent(id,payload)
        val activity = app.packageManager.getActivityInfo(intent.component!!,0)
        assertTrue(activity.exported)
        assertEquals("dev.localworkbench.phone.permission.LOCAL_CALLS", activity.permission)
        assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,app.checkSelfPermission(activity.permission))
        assertEquals(id,intent.getStringExtra("draftId"))
        assertEquals(payload.s("recipients"),intent.getStringExtra("recipients"))
        assertEquals(payload.s("body"),intent.getStringExtra("body"))
        assertTrue(runCatching { composer.intent(id,obj("recipients" to "bad","body" to "test")) }.isFailure)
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
