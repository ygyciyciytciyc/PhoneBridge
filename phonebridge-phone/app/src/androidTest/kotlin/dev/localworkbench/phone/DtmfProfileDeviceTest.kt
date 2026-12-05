package dev.localworkbench.phone

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class DtmfProfileDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun settingsCreateEditReorderAndDeleteASavedProfile() {
        val app = ui.activity.app
        val name = "Test meeting " + UUID.randomUUID().toString().take(8)
        try {
            ui.onNodeWithContentDescription("More options").performClick()
            ui.onNodeWithText("Settings").performClick()
            ui.onNodeWithText("DTMF profiles").performScrollTo().performClick()
            ui.onNodeWithText("Enter a meeting code when the bridge is ready").performScrollTo().performClick()
            ui.onNodeWithText("Profile name").performTextReplacement(name)
            ui.onNodeWithText("Gap between tones (ms)").performTextReplacement("0")
            ui.onNodeWithText("Save profile").assertIsNotEnabled()
            ui.onNodeWithText("Gap between tones (ms)").performTextReplacement("300")
            ui.onNodeWithText("Save profile").performClick()
            ui.onNodeWithText(name).performScrollTo().performClick()
            ui.onNodeWithContentDescription("Options for step 3").performScrollTo().performClick()
            ui.onNodeWithText("Move up").performClick()
            ui.onNodeWithText("2. Send digits").performScrollTo().performClick()
            ui.onNodeWithText("Digits").performTextReplacement("42#")
            ui.onNodeWithText("Apply step").performClick()
            ui.onNodeWithText("Save profile").performClick()
            val stored = DtmfProfileStore(app.getSharedPreferences("dtmf_profiles", Context.MODE_PRIVATE))
                .profiles.single { it.name == name }
            assertEquals(300, stored.gapMs)
            assertEquals(DtmfStep(DtmfAction.TONES, "42#"), stored.steps[1])
            assertEquals(DtmfAction.PRIVATE, stored.steps.last().action)
            ui.onNodeWithText(name).performScrollTo().performClick()
            ui.onNodeWithText("Delete profile").performScrollTo().performClick()
            ui.onNodeWithText("Confirm").performClick()
            ui.onNodeWithText(name).assertDoesNotExist()
        } finally {
            ui.runOnIdle { app.dtmfProfiles.profiles.filter { it.name == name }.forEach { app.dtmfProfiles.delete(it.id) } }
        }
    }

    @Test fun privateDigitsRequireConfirmationOnEveryRun() {
        val app = ui.activity.app
        val file = "test-dtmf-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val store = DtmfProfileStore(prefs)
        val profile = DtmfTemplate.CONFERENCE.draft().copy(name = "Test bridge")
        val sent = CopyOnWriteArrayList<Char>()
        try {
            store.save(profile)
            ui.activityRule.scenario.onActivity { a -> a.setContent {
                PhoneTheme { CallKeypad(DialerStyle.read(app.book.prefs), tone = sent::add, close = {}, profiles = store) }
            } }
            repeat(2) { run ->
                ui.onNodeWithText("DTMF profiles").performScrollTo().performClick()
                ui.onNodeWithText("Test bridge").performClick()
                ui.onNodeWithText("Start profile").performClick()
                ui.onNodeWithText("Continue").performClick()
                ui.onNodeWithText("Confirm and send").assertIsNotEnabled()
                ui.onNodeWithText("Private digits").performTextReplacement("721")
                ui.onNodeWithText("Confirm and send").assertIsEnabled()
                assertEquals(emptyList<Char>(), sent.toList())
                if (run == 0) ui.onNodeWithText("Stop").performClick() else {
                    ui.onNodeWithText("Confirm and send").performClick()
                    ui.waitUntil(5000) { ui.onAllNodesWithText("Profile complete").fetchSemanticsNodes().isNotEmpty() }
                    assertEquals("721#", sent.joinToString(""))
                    ui.onNodeWithText("Profile complete").assertExists()
                }
            }
            assertFalse(prefs.getString(profile.id, null).orEmpty().contains("721"))
            assertEquals(profile, DtmfProfileStore(prefs).profiles.single())
        } finally { app.deleteSharedPreferences(file) }
    }

    @Test fun unreadableGateInvalidatesTheEntireProfile() {
        val app = ui.activity.app
        val file = "test-dtmf-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        try {
            val profile = DtmfTemplate.VOICEMAIL.draft()
            DtmfProfileStore(prefs).save(profile)
            val raw = prefs.getString(profile.id, null)!!
            prefs.edit().putString(profile.id, raw.replace("PRIVATE", "UNKNOWN")).apply()
            assertTrue(DtmfProfileStore(prefs).profiles.isEmpty())
        } finally { app.deleteSharedPreferences(file) }
    }
}
