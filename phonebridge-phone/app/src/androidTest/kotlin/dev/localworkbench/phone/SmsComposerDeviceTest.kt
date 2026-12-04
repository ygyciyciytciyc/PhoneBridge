package dev.localworkbench.phone

import android.app.Activity
import android.graphics.Bitmap
import android.telephony.SmsMessage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SmsComposerDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<SmsActivity>()

    @Test fun multiRecipientUnicodeEditingAndPersistentDraft() {
        val context = ui.activity
        val notebook = SmsNotebook(context)
        val previous = notebook.last()
        val mark = "Meeting " + UUID.randomUUID()
        try {
            ui.onNodeWithText("New").performClick()
            ui.onNodeWithText("Recipients").performTextInput("+12025550194, +12025550195")
            val text = mark + " 今日".repeat(36)
            ui.onNodeWithText("Message").performTextInput(text)
            val length = SmsMessage.calculateLength(text,false)
            Assert.assertTrue(length[0] > 1)
            ui.onNodeWithText("${length[0]} SMS parts per recipient",substring=true).performScrollTo().assertIsDisplayed()
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText(text).assertExists()
            ui.onNodeWithText("+12025550194, +12025550195").assertExists()
            ui.onNodeWithText("Review SMS").performScrollTo().assertIsEnabled()
            if (InstrumentationRegistry.getArguments().getString("captureJournal") == "true") {
                val cache = context.cacheDir
                File(cache,"sms-ui.txt").writeText(ui.onRoot().printToString())
                File(cache,"sms-ui.png").outputStream().use { out ->
                    check(ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG,100,out))
                }
            }
        } finally {
            notebook.list().filter { it.body.startsWith(mark) }.forEach { notebook.remove(it.id) }
            if (previous != null) notebook.save(previous)
        }
    }

    @Test fun androidSmsSegmentationAndSendCallbacksReachThePrivateReceiver() {
        val app = ui.activity.applicationContext as PhoneApp
        val draft = SmsDraft(recipients="+12025550196",body="明日".repeat(80))
        val segments = app.getSystemService(android.telephony.SmsManager::class.java).divideMessage(draft.body)
        Assert.assertTrue(segments.size > 1)
        Assert.assertEquals(draft.body,segments.joinToString(""))
        try {
            app.smsLedger.submit(draft,segments) { _, recipient ->
                // Deliver Android's sent callbacks locally. The radio is never invoked by this fixture.
                segments.indices.forEach { part -> smsResultIntent(app,draft.id,recipient,part).send(Activity.RESULT_OK) }
            }
            ui.waitUntil(5000) { app.smsLedger.progress(draft.id).sent == segments.size }
        } finally { app.smsLedger.forget(draft.id) }
    }

    @Test fun multipartSendResultsAreDurableAndDuplicateSubmissionsAreRefused() {
        val context = ui.activity.applicationContext
        val db = "test-sms-" + UUID.randomUUID()
        val draft = SmsDraft(recipients="+1 (202) 555-0194; +12025550195,+12025550194",body="A".repeat(305))
        Assert.assertNull(smsRecipients("call me")); Assert.assertNull(smsRecipients("2,".repeat(21)))
        try {
            SmsLedger(context,db).use { ledger ->
                val sent = mutableListOf<String>()
                ledger.submit(draft,arrayListOf("part one","part two")) { recipient,index ->
                    sent += recipient
                    if (index == 1) error("Fictional radio unavailable")
                    ledger.result(draft.id,index,0,Activity.RESULT_OK)
                    ledger.result(draft.id,index,0,1) // Duplicate callback cannot change a confirmed part.
                }
                Assert.assertEquals(listOf("+12025550194","+12025550195"),sent)
                Assert.assertEquals(1,ledger.progress(draft.id).pending)
            }
            SmsLedger(context,db).use { ledger ->
                ledger.result(draft.id,0,1,Activity.RESULT_OK)
                val state = ledger.progress(draft.id)
                Assert.assertEquals(4,state.total); Assert.assertEquals(2,state.failed); Assert.assertEquals(2,state.sent)
                Assert.assertTrue(runCatching { ledger.submit(draft,arrayListOf("again")) { _,_ -> error("unexpected send") } }.isFailure)
            }
        } finally { context.deleteDatabase(db) }
    }
}
