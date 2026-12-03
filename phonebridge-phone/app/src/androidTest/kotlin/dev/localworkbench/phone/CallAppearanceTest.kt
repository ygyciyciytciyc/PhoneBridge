package dev.localworkbench.phone

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.telecom.Call
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class CallAppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var preferences: SharedPreferences
    private lateinit var original: Map<String, *>
    private fun isTestPreference(key: String) = key.startsWith("callStyle.") || key.startsWith("dialer.") || key == "answerGesture" || key == "callLayout"

    @Before fun setAppearance() {
        preferences = ui.activity.app.book.prefs
        original = preferences.all.filterKeys(::isTestPreference)
        preferences.edit(commit = true) {
            original.keys.forEach(::remove)
            putBoolean("callStyle.migrated", true)
            putString("dialer.background", "BLACK")
            putString("answerGesture", "Tap")
        }
    }

    @After fun restoreAppearance() {
        preferences.edit(commit = true) {
            preferences.all.keys.filter(::isTestPreference).forEach(::remove)
            original.forEach { (key, value) -> when (value) {
                is String -> putString(key, value)
                is Int -> putInt(key, value)
                is Boolean -> putBoolean(key, value)
            } }
        }
    }

    private fun settings() {
        ui.onNodeWithContentDescription("More options").performClick()
        ui.onNodeWithText("Settings").performClick()
        ui.onNodeWithText("Call appearance").performScrollTo().performClick()
        ui.onNodeWithText("Call screen style").performScrollTo().performClick()
    }
    private fun incoming() {
        ui.onNodeWithText("Preview incoming call").performClick()
        ui.onNodeWithText("Incoming call").assertIsDisplayed()
    }

    @Test fun incomingActiveHoldMuteAudioAndDeclineUseTheCallFace() {
        settings()
        incoming()
        ui.onNodeWithText("Avery Quinn").assertIsDisplayed()
        ui.onNodeWithText("Answer").performClick()
        ui.onNodeWithText("Mute").performClick()
        ui.onNodeWithText("Unmute").assertIsDisplayed()
        ui.onNodeWithText("Hold").performClick()
        ui.onNodeWithText("On hold").assertIsDisplayed()
        ui.onNodeWithText("Resume").performClick()
        ui.onNodeWithText("Audio").performClick()
        ui.onNodeWithText("Speaker").performClick()
        ui.onNodeWithText("Audio").performClick()
        ui.onNodeWithText("Speaker · Current").assertIsDisplayed()
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Keypad").performClick()
        ui.onNodeWithText("6").performClick()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("End call").performClick()
        incoming()
        ui.onNodeWithText("Decline").performClick()
        ui.onNodeWithText("Match dialer appearance").assertIsDisplayed()
        assertTrue(ui.activity.app.calls.entries.isEmpty())
    }

    @Test fun aTapCannotTriggerSwipeToAnswer() {
        preferences.edit(commit = true) { putString("answerGesture", "Swipe") }
        settings()
        incoming()
        val answer = ui.onNodeWithContentDescription("Swipe to answer")
        answer.performTouchInput { click() }
        ui.onNodeWithText("Incoming call").assertIsDisplayed()
        answer.performTouchInput { swipeRight() }
        ui.onNodeWithText("End call").assertIsDisplayed().performClick()
    }

    @Test fun callStyleCanFollowOrKeepItsOwnSettings() {
        preferences.edit(commit = true) { putString("dialer.accent", "#874BBB"); putString("dialer.layout", "TEXT") }
        settings()
        ui.onNodeWithText("Edit shared appearance").performClick()
        ui.onNodeWithText("#874BBB").assertExists()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Match dialer appearance").performClick()
        ui.onNodeWithText("Control shape").performScrollTo().performClick()
        ui.onNodeWithText("Rounded square").performClick()
        ui.onNodeWithContentDescription("Blue").performScrollTo().performClick()
        ui.onNodeWithText("Call background").performScrollTo().performClick()
        ui.onNodeWithText("Animated aurora").performClick()
        val call = DialerStyle.read(preferences, calls = true)
        assertEquals(KeyShape.SQUARE, call.shape)
        assertEquals(Backdrop.AURORA, call.backdrop)
        assertEquals(NumberLayout.TEXT, call.layout)
        assertEquals(accentPresets["Blue"], call.accent)
        ui.onNodeWithText("Preview active call").performScrollTo().performClick()
        ui.onNodeWithText("Keypad").performClick()
        ui.onNodeWithText("Touch tones").assertIsDisplayed()
        ui.onNodeWithText("2").assertDoesNotExist()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("End call").performClick()
        ui.onNodeWithText("Match dialer appearance").performScrollTo().performClick()
        assertEquals(DialerStyle.read(preferences), DialerStyle.read(preferences, calls = true))
        ui.onNodeWithText("Match dialer appearance").performClick()
        assertEquals(call, DialerStyle.read(preferences, calls = true))
    }

    @Test fun typedTonesWaitForSendAndClosingCancelsTheRemainder() {
        val sent = CopyOnWriteArrayList<Char>()
        val style = DialerStyle.read(preferences).copy(layout = NumberLayout.BOTH)
        ui.activityRule.scenario.onActivity { activity -> activity.setContent {
            var open by remember { mutableStateOf(true) }
            MaterialTheme { if (open) CallKeypad(style, tone = { sent.add(it) }, close = { open = false }) }
        } }
        ui.onNodeWithText("5").performClick()
        assertEquals(listOf('5'), sent.toList())
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("9X*#")
        field.assertTextContains("9*#")
        assertEquals(listOf('5'), sent.toList())
        ui.onNodeWithText("Send tones").performClick()
        ui.waitUntil(4000) { sent.size == 4 }
        assertEquals("59*#", sent.joinToString(""))
        ui.waitUntil(4000) { ui.onAllNodesWithText("Send tones").fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(hasSetTextAction()).performTextReplacement("012345678901234567890123456789")
        ui.onNodeWithText("Send tones").performClick()
        ui.onNodeWithText("Done").performClick()
        val length = sent.size
        ui.mainClock.advanceTimeBy(9000)
        ui.waitForIdle()
        assertEquals(length, sent.size)
        assertTrue(length < 34)
    }

    @Test fun existingCallMediaAndRingtoneSurviveUpgrade() {
        val context = ui.activity.applicationContext
        val name = "call-style-test-" + UUID.randomUUID()
        val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            val video = "content://test/old-call-video"
            p.edit(commit = true) { putString("videoBackground", video); putBoolean("backgroundAudio", true) }
            DialerStyle.importLegacyCallBackground(p)
            val migrated = DialerStyle.read(p, calls = true)
            assertEquals(Backdrop.VIDEO, migrated.backdrop)
            assertEquals(video, migrated.video)
            migrated.linkCalls(p, true)
            DialerStyle.importLegacyCallBackground(p)
            assertEquals(Backdrop.BLACK, DialerStyle.read(p, calls = true).backdrop)
            assertEquals(video, p.getString("videoBackground", null))
            assertTrue(p.getBoolean("backgroundAudio", false))
        } finally { context.deleteSharedPreferences(name) }
    }

    @Test fun independentWallpaperAndLandscapeKeepCallActionsAccessible() {
        preferences.edit(commit = true) {
            putBoolean("callStyle.linked", false)
            putString("callStyle.background", "WALLPAPER")
        }
        val flag = WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
        ui.activityRule.scenario.onActivity { assertEquals(0, it.window.attributes.flags and flag) }
        ActivityScenario.launch<CallPreviewActivity>(CallPreviewActivity.intent(ui.activity, incoming = false)).use { preview ->
            ui.onNodeWithText("End call").assertExists()
            preview.onActivity {
                assertTrue(it.window.attributes.flags and flag != 0)
                assertFalse(it.window.attributes.areWallpaperTouchEventsEnabled())
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            ui.waitUntil(5000) {
                var landscape = false
                preview.onActivity { landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                landscape
            }
            ui.onNodeWithText("Mute").performScrollTo().performClick()
            ui.onNodeWithText("Unmute").assertIsDisplayed()
            ui.onNodeWithText("End call").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun videoOverlayExposesOnlyAvailableCameraActions() {
        val actions = CopyOnWriteArrayList<CallControl>()
        val style = DialerStyle.read(preferences)
        ui.activityRule.scenario.onActivity { a -> a.setContent {
            var camera by remember { mutableStateOf(false) }
            MaterialTheme {
                CallFace(CallFaceState("Test caller", "", Call.STATE_ACTIVE, video = true, cameraOn = camera), style) {
                    if (it == CallControl.CAMERA) camera = !camera
                    actions.add(it)
                }
            }
        } }
        ui.onNodeWithText("Flip camera").assertIsNotEnabled()
        ui.onNodeWithText("Camera on").performClick()
        ui.onNodeWithText("Flip camera").assertIsEnabled().performClick()
        ui.onNodeWithContentDescription("More").performClick()
        assertEquals(listOf(CallControl.CAMERA, CallControl.FLIP, CallControl.MORE), actions.toList())
    }
}
