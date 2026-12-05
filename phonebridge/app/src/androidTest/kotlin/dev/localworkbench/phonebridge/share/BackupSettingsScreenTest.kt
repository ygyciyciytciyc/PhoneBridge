package dev.localworkbench.phonebridge.share

import android.os.Bundle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.ShareExperienceActivity
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupSettingsScreenTest {
    @get:Rule val ui=createAndroidComposeRule<ShareExperienceActivity>()

    @Test fun inspectPairedDesktopPermissions() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("backupSettingsSnapshot")=="yes")
        ui.onNodeWithText("Share a folder with desktop").performClick()
        val labels=listOf("Versioned backups","Back up PhoneBridge records","Choose read-only folder","Choose folder for editing")
        labels.forEach { ui.onNodeWithText(it).assertIsDisplayed() }
        InstrumentationRegistry.getInstrumentation().sendStatus(1,Bundle().apply {
            putString("backupPageReady","yes")
            putString("appHierarchy",labels.joinToString(" | "))
        })
        // Keep the actual displayed page available for the USB screenshot.
        Thread.sleep(18_000)
    }
}
