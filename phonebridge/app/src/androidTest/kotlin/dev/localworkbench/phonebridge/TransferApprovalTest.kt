package dev.localworkbench.phonebridge

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransferApprovalTest {
    private fun <T> withApp(block:suspend (Bridge)->T):T {
        return ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var app:Bridge
            scenario.onActivity {app=it.app}
            runBlocking { withContext(Dispatchers.Main.immediate){block(app)} }
        }
    }

    @Test fun cancellingProtectedIncomingAndOutgoingMovesNoBytes()=withApp { app->
        val original=app.settings.flow.first()
        val share=app.sharing
        val peer=ShareContact("fixture","Test recipient")
        suspend fun resolve() {
            if(app.transferApproval.available()) {
                withTimeout(5000){app.transferApproval.pending.first {it!=null}}
                delay(500)
                app.transferApproval.cancel()
            }
            withTimeout(4000) {share.ui.first {!it.busy && it.status.contains("Verification incomplete")}}
            assertEquals(0L,share.ui.value.bytes)
        }
        try {
            app.settings.edit {it.copy(verifySending=true,verifyReceiving=true)}
            share.setVisible(true,true)
            assertTrue(share.receivePhone(peer,ShareKeys.grant(ShareKeys.randomBytes(32)),"NFC"))
            resolve()
            share.select(emptyList(),"Synthetic verification test")
            withTimeout(3000){share.ui.first {it.files.isNotEmpty() && !it.preparing}}
            share.sendPhone(peer,ShareKeys.grant(ShareKeys.randomBytes(32)),"NFC")
            resolve()
            assertTrue(share.ui.value.files.isNotEmpty())
            assertTrue(share.ui.value.retryNfc)
        } finally {
            app.transferApproval.cancel()
            share.clear()
            app.settings.edit {it.copy(verifySending=original.verifySending,verifyReceiving=original.verifyReceiving)}
        }
    }

    @Test fun externalSenderCompletesOneDesktopTransfer(){
        val mode=InstrumentationRegistry.getArguments().getString("fileApprovalFixture")
        assumeTrue(mode in setOf("outgoing","return"))
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Bridge
        // This scenario deliberately leaves the Activity for the external Sharesheet and system Wi-Fi dialog.
        // Own the application operation only; Samsung owns the lifetime of those separate activities.
        app.startActivity(android.content.Intent(app,MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        runBlocking(Dispatchers.Main.immediate) {
            if(mode=="outgoing")assertTrue(app.transferApproval.available())
            val before=app.settings.flow.first()
            try {
                if(mode=="outgoing")app.settings.edit {it.copy(verifySending=true)}
                withTimeout(45_000){app.link.ui.first {it.authenticated}}
                android.util.Log.i("PhoneBridgeFiles","Ready for witnessed outgoing transfer")
                withTimeout(155_000){app.sharing.ui.first {it.method=="Paired PC" && !it.busy &&
                    it.bytes==443213L && it.status=="Sent 2 files"}}
                withTimeoutOrNull(60_000){app.link.ui.first {it.authenticated}}
            } finally {app.settings.edit {it.copy(verifySending=before.verifySending)}}
        }
    }

    /** Explicitly selected, USB-witnessed test. The PC must send its synthetic file through the normal live service. */
    @Test fun enrolledBiometricApprovesOneDesktopTransfer(){
        assumeTrue(InstrumentationRegistry.getArguments().getString("fileApprovalFixture")=="1")
        withApp {app->
            assertTrue("An enrolled strong biometric is required",app.transferApproval.available())
            val before=app.settings.flow.first()
            try {
                app.settings.edit {it.copy(verifyReceiving=true)}
                withTimeout(45_000){app.link.ui.first {it.authenticated}}
                android.util.Log.i("PhoneBridgeFiles","Ready for witnessed incoming transfer")
                withTimeout(90_000){app.sharing.ui.first {it.method=="Paired PC" && !it.busy &&
                    it.bytes==352149L && it.status=="Saved 1 file to Downloads/PhoneBridge"}}
            } finally {app.settings.edit {it.copy(verifyReceiving=before.verifyReceiving)}}
        }
    }
}
