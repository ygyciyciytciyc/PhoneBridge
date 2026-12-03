package dev.localworkbench.phone

import android.content.SharedPreferences
import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DialerAppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var prefs: SharedPreferences
    private lateinit var previous: Map<String, *>

    @Before fun startWithFreshAppearance() {
        prefs = ui.activity.app.book.prefs
        previous = prefs.all.filterKeys { it.startsWith("dialer.") }
        prefs.edit(commit = true) {
            previous.keys.forEach(::remove)
            putString("dialer.background", "BLACK")
        }
        ui.activityRule.scenario.onActivity { it.dial = "+12025550183" }
    }

    @After fun restoreAppearance() {
        prefs.edit(commit = true) {
            prefs.all.keys.filter { it.startsWith("dialer.") }.forEach(::remove)
            previous.forEach { (key, value) -> when (value) {
                is String -> putString(key, value)
                is Int -> putInt(key, value)
                is Boolean -> putBoolean(key, value)
            } }
        }
    }

    private fun openAppearance() {
        ui.onNodeWithContentDescription("More options").performClick()
        ui.onNodeWithText("Dialer appearance").performClick()
    }
    private fun select(setting: String, choice: String) {
        ui.onNodeWithText(setting).performScrollTo().performClick()
        ui.onNodeWithText(choice).performClick()
    }

    @Test fun textAndKeypadEditTheSameNumberAtTheCursor() {
        openAppearance()
        select("Input layout", "Keypad and text field")
        ui.onNodeWithContentDescription("Back").performClick()
        val number = ui.onNodeWithContentDescription("Phone number")
        number.performClick().performTextReplacement("+1 (202) 555-0183")
        number.assertTextEquals("+12025550183")
        number.performTextInputSelection(TextRange(2, 5))
        ui.onNodeWithText("8").performScrollTo().performClick()
        number.assertTextEquals("+185550183")
        ui.onNodeWithContentDescription("Delete digit").performScrollTo().performClick()
        number.assertTextEquals("+15550183")
        number.performImeAction()
        ui.activityRule.scenario.onActivity { assertTrue(it.app.calls.entries.isEmpty()) }
        openAppearance()
        select("Input layout", "Text field only")
        ui.onNodeWithContentDescription("Back").performClick()
        number.assertTextEquals("+15550183")
        ui.onNodeWithText("8").assertDoesNotExist()
        ui.onNodeWithContentDescription("Call").assertIsDisplayed()
    }

    @Test fun customKeypadPersistsAcrossActivityRecreation() {
        openAppearance()
        select("Key shape", "Rounded square")
        select("Key size", "Compact")
        ui.onNodeWithText("Show key letters").performClick()
        ui.onNodeWithText("Custom accent").performScrollTo().performClick()
        ui.onNode(hasSetTextAction()).performTextReplacement("#6B59DE")
        ui.onNodeWithText("Apply").performClick()
        select("Keypad background", "Animated aurora")
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("Compact").assertExists()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("ABC").assertDoesNotExist()
        ui.onNodeWithText("+12025550183").assertIsDisplayed()
        assertEquals("#6B59DE", prefs.getString("dialer.accent", null))
        assertEquals("AURORA", prefs.getString("dialer.background", null))
        ui.onNodeWithText("2").performClick()
        ui.onNodeWithText("+120255501832").assertIsDisplayed()
    }

    @Test fun anEditableSelectionSurvivesRecreation() {
        openAppearance()
        select("Input layout", "Text field only")
        ui.onNodeWithContentDescription("Back").performClick()
        val number = ui.onNodeWithContentDescription("Phone number")
        number.performClick().performTextInputSelection(TextRange(2, 5))
        ui.activityRule.scenario.recreate()
        number.assertTextEquals("+12025550183")
        ui.activityRule.scenario.onActivity { assertEquals(TextRange(2, 5), it.dialEntry.selection) }
        number.performTextInput("8")
        number.assertTextEquals("+185550183")
    }

    @Test fun systemWallpaperIsScopedToTheKeypad() {
        openAppearance()
        select("Keypad background", "System wallpaper")
        ui.onNodeWithContentDescription("Back").performClick()
        val flag = WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
        ui.runOnIdle {
            assertTrue(ui.activity.window.attributes.flags and flag != 0)
            assertFalse(ui.activity.window.attributes.areWallpaperTouchEventsEnabled())
        }
        ui.onNodeWithText("Favorites").performClick()
        ui.runOnIdle { assertEquals(0, ui.activity.window.attributes.flags and flag) }
        ui.onNodeWithText("Keypad").performClick()
        ui.runOnIdle { assertTrue(ui.activity.window.attributes.flags and flag != 0) }
    }
}
