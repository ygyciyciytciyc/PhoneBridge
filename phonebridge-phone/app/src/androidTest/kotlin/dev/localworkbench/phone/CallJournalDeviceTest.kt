package dev.localworkbench.phone

import android.graphics.Bitmap
import android.provider.CallLog.Calls
import android.telecom.Call
import android.telecom.TelecomManager
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.StringWriter
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CallJournalDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val number = "+12025550194"
    private fun recent(id: Long, date: Long = id, visible: Boolean = true) = Recent(id,number,"Fixture",Calls.MISSED_TYPE,
        date,0,"slot",false,if (visible) TelecomManager.PRESENTATION_ALLOWED else TelecomManager.PRESENTATION_RESTRICTED)

    @Test fun journalSurvivesRestartSearchesTagsAndRestoresCallAssociations() {
        val context = ui.activity.applicationContext
        val db = "test-journal-" + UUID.randomUUID()
        val call = recent(41)
        try {
            CallJournal(context,db).use { journal ->
                journal.save(JournalNote(number,"","Fixture","Discuss the proposal, then \"review\"\nnext week","Project, Travel",100))
                journal.save(JournalNote(number,journal.callKey(call),"Fixture","Échéance","meeting",200))
                journal.markHandled(listOf(call))
            }
            CallJournal(context,db).use { journal ->
                assertEquals(1,journal.search("TRAVEL").size)
                assertEquals(1,journal.search("échéance").size)
                assertTrue(journal.search("%").isEmpty())
                assertTrue(journal.incoming(listOf("+1 (202) 555-0194")).contains("proposal"))
                assertEquals("",journal.incoming(listOf("")))
                assertTrue(journal.missed(listOf(call.copy(id=999))).isEmpty())
                assertEquals(2,journal.missed(listOf(recent(42),recent(43,visible=false))).size)
                val csv = StringWriter().also { journal.writeCsv(it,listOf(call.copy(id=999),recent(43,visible=false))) }.toString()
                assertTrue(csv.contains("""'$number""")); assertTrue(csv.contains("Échéance"))
                assertTrue(csv.contains("then \"\"review\"\"\nnext week"))
                assertTrue(csv.contains("\"call\",\"\",\"\",\"43\""))
                val existing = journal.search("meeting").single()
                journal.save(existing.copy(body="stale backup"),overwrite=false)
                assertEquals(existing,journal.search("meeting").single())
                journal.edit(existing.copy(body="New notes"),existing.updated)
                assertTrue(runCatching { journal.edit(existing.copy(body="Stale edit"),existing.updated) }.isFailure)
                assertEquals("New notes",journal.search("meeting").single().body)
            }
        } finally { context.deleteDatabase(db) }
    }

    @Test fun editFindAndDisplayAFictionalContactNote() {
        val journal = ui.activity.app.book.journal
        val term = "Journal fixture " + UUID.randomUUID().toString().take(8)
        // Preserve any existing conversation for this fictional number.
        val previous = journal.search(numbers=listOf(number)).firstOrNull { it.callKey.isEmpty() }
        try {
            if (previous != null) journal.save(previous.copy(body="",tags=""))
            ui.onNodeWithContentDescription("More options").performClick()
            ui.onNodeWithText("Call journal").performClick()
            ui.onNodeWithText("Add contact note").performClick()
            ui.onNodeWithText("Phone number").performTextInput(number)
            ui.onNodeWithText("Contact name (optional)").performTextInput("Avery Quinn")
            ui.onNodeWithText("Conversation notes").performTextInput(term)
            ui.onNodeWithText("Tags, separated by commas").performTextInput("Design, Follow-up")
            ui.onNodeWithText("Save").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText(term).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(hasSetTextAction()).performTextInput(term)
            ui.onNodeWithText("Design, Follow-up").assertIsDisplayed()
            if (InstrumentationRegistry.getArguments().getString("captureJournal") == "true") {
                val cache = ui.activity.cacheDir
                File(cache,"journal-ui.txt").writeText(ui.onRoot().printToString())
                File(cache,"journal-ui.png").outputStream().use { out ->
                    check(ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG,100,out))
                }
            }
            val note = journal.incoming(listOf(number))
            assertEquals(term,note)
            ui.activityRule.scenario.onActivity { a -> a.setContent { PhoneTheme {
                CallFace(CallFaceState("Avery Quinn",number, Call.STATE_RINGING,contactNote=note),
                    DialerStyle.read(a.app.book.prefs)) {}
            } } }
            ui.onNodeWithText("Contact note").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(term).assertExists()
        } finally {
            journal.save(previous ?: JournalNote(number,"","","","",0))
        }
    }
}
