package dev.localworkbench.phone

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.InCallService
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class) class PhoneDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun pressingDigitsNeverPlacesACall() {
        ui.onNodeWithText("8").performClick()
        ui.onNodeWithText("3").performClick()
        ui.onNodeWithText("83").assertIsDisplayed()
        ui.activityRule.scenario.onActivity { Assert.assertTrue(it.app.calls.entries.isEmpty()) }
    }
    @Test fun settingsAndPrimaryTabsWorkWithoutADesktop() {
        ui.onNodeWithText("Favorites").performClick()
        ui.onNodeWithText("Keypad").performClick()
        ui.onNodeWithContentDescription("More options").performClick()
        ui.onNodeWithText("Settings").performClick()
        ui.onNodeWithText("Call controls").performClick()
        ui.onNodeWithText("Answer gesture").assertIsDisplayed()
    }
    @Test fun telecomDeclarationsAndProtectedAudioGate() {
        ui.activityRule.scenario.onActivity { a ->
            val info=a.packageManager.getServiceInfo(ComponentName(a,PhoneService::class.java),PackageManager.GET_META_DATA)
            Assert.assertEquals("android.permission.BIND_INCALL_SERVICE",info.permission)
            Assert.assertTrue(info.metaData.getBoolean("android.telecom.IN_CALL_SERVICE_UI"))
            Assert.assertTrue(info.metaData.getBoolean("android.telecom.IN_CALL_SERVICE_RINGING"))
            Assert.assertTrue(info.exported)
            val dial=Intent(Intent.ACTION_DIAL,Uri.parse("tel:5550101")).setPackage(a.packageName)
            Assert.assertNotNull(dial.resolveActivity(a.packageManager))
            if (!a.granted("android.permission.CAPTURE_AUDIO_OUTPUT")) Assert.assertFalse(a.app.recording.available)
        }
    }
    @Test fun standaloneDialerOwnsNoDesktopConnection() {
        val a=ui.activity
        val pm=a.packageManager
        val declared=pm.getPackageInfo(a.packageName,PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrueNoDesktopPermissions(declared)
        Assert.assertNull(Intent(Intent.ACTION_VIEW,Uri.parse("phonebridgephone://pair")).setPackage(a.packageName).resolveActivity(pm))
        val service=pm.getServiceInfo(ComponentName(a,LocalCallService::class.java),0)
        Assert.assertEquals("dev.localworkbench.phone.permission.LOCAL_CALLS",service.permission)
        val preview = pm.getActivityInfo(ComponentName(a.packageName, dev.localworkbench.telecomipc.CallWire.CALL_SCREEN), 0)
        Assert.assertEquals(service.permission, preview.permission)
        Assert.assertEquals(android.content.pm.PermissionInfo.PROTECTION_SIGNATURE,pm.getPermissionInfo(service.permission,0).protection)
        ui.onNodeWithContentDescription("More options").performClick()
        ui.onNodeWithText("Desktop").assertDoesNotExist()
        ui.onNodeWithText("Settings").performClick()
        ui.onNodeWithText("Desktop").assertDoesNotExist()
    }

    private fun assertTrueNoDesktopPermissions(requested:Set<String>) {
        val pcPermissions=setOf("INTERNET","ACCESS_NETWORK_STATE","ACCESS_LOCAL_NETWORK","ACCESS_WIFI_STATE","CHANGE_NETWORK_STATE","NEARBY_WIFI_DEVICES","FOREGROUND_SERVICE_CONNECTED_DEVICE")
        Assert.assertTrue(requested.intersect(pcPermissions.map { "android.permission."+it }.toSet()).isEmpty())
    }
}
