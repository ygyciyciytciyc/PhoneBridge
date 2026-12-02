package dev.localworkbench.phonebridge

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import java.security.*
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    @get:Rule val ui=createAndroidComposeRule<MainActivity>()
    @Test fun dashboardAndFeaturePagesAreNavigable() {
        ui.onNodeWithText("PhoneBridge").assertIsDisplayed()
        ui.onNodeWithText("Voicemail").performClick()
        ui.onNodeWithText("View audio routing").assertIsDisplayed()
        ui.onNodeWithText("View audio routing").performClick()
        val device = ui.runOnIdle { ui.activity.app.device.value }
        val route = when {
            device.b("audio") -> "PC call audio active"
            device.b("hfp") -> "PC hands-free connected"
            else -> "Phone audio"
        }
        ui.onNodeWithText(route).assertIsDisplayed()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Messages").performClick()
        ui.onNodeWithText("Notification sync").assertIsDisplayed()
    }
    @Test fun malformedInvitationDoesNotChangeTrust() {
        assertTrue(runCatching {Invitation.parse("phonebridge://pair?v=1&host=8.8.8.8")}.isFailure)
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Connection").performClick()
        ui.onNodeWithText("Pair a desktop").performClick()
        ui.onNodeWithText("Desktop invitation").performTextInput("invalid")
        ui.onNode(hasText("Pair desktop") and hasClickAction()).performClick()
        ui.onNodeWithText("Enter a complete PhoneBridge invitation.").assertIsDisplayed()
    }
    @Test fun keystoreSignsDesktopBoundNonce() {
        val p=Peer("desktop-test","Test","192.168.1.4",9443,"unused")
        val n=b64(ByteArray(32){it.toByte()}); val proof=BridgeSecurity.proof(p,n,null)
        val pub=proof.s("publicKey"); val key=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getUrlDecoder().decode(pub)))
        val verifier=Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(key); verifier.update("PhoneBridge/1\ndesktop-test\n$n\n$pub".toByteArray())
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(proof.s("signature"))))
    }
    @Test fun journalRejectsReplayIndependentlyForEachPeer()=runBlocking {
        val db=Room.inMemoryDatabaseBuilder(ui.activity,BridgeDb::class.java).build()
        try {
            val dao=db.journal(); val receipt=Receipt("peer-a","call-id",42)
            assertNotEquals(-1L,dao.reserve(receipt)); assertEquals(-1L,dao.reserve(receipt))
            dao.finish(receipt.copy(ok=true,reason="accepted")); assertTrue(dao.receipt("peer-a","call-id")!!.ok)
            assertNotEquals(-1L,dao.reserve(receipt.copy(peer="peer-b")))
        } finally { db.close() }
    }
}
