package dev.localworkbench.phone

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpamSettingsDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun manageAFictionalRuleAndNavigateToCommunityImport() {
        val pattern = "+1202555018?"
        val spam = ui.activity.app.spam
        val existing = spam.directory.rules().any { it == SpamRule("wildcard", pattern) }
        ui.onNodeWithContentDescription("More options").performClick()
        ui.onNodeWithText("Settings").performClick()
        ui.onNodeWithText("Caller ID and blocking").performScrollTo().performClick()
        if (InstrumentationRegistry.getArguments().getString("captureSpam") == "true") {
            ui.onNodeWithText("Spam protection").assertIsDisplayed()
            val labels = listOf("Caller ID and spam role", "Reject numbers outside contacts", "Number rules", "Community lists")
            labels.forEach { ui.onNodeWithText(it).assertExists() }
            val cache = ui.activity.cacheDir
            File(cache, "spam-qa-hierarchy.txt").writeText(labels.joinToString("\n"))
            val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
            File(cache, "spam-qa.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        ui.onNodeWithText("Number rules").performScrollTo().performClick()
        try {
            if (!existing) {
                ui.onNodeWithText("Block wildcard").performScrollTo().performClick()
                ui.onNode(hasSetTextAction()).performTextInput(pattern)
                ui.onNodeWithText("Save").performClick()
            }
            ui.waitUntil(5000) { ui.onAllNodesWithText(pattern).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(pattern).performScrollTo().assertIsDisplayed()
            if (!existing) {
                ui.onNodeWithText(pattern).performClick()
                ui.onNodeWithText("Confirm").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithText(pattern).fetchSemanticsNodes().isEmpty() }
            }
            ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            ui.onNodeWithText("Community lists").performScrollTo().performClick()
            ui.onNodeWithText("Import community list").assertIsDisplayed()
        } finally {
            if (!existing) spam.changeRule("wildcard", pattern, false)
        }
    }
}
