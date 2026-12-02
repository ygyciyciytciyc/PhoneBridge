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

@RunWith(AndroidJUnit4::class) class PersonalFeaturesDeviceTest {
    @Test fun focusedSavedClipboardUsesSyntheticTextAndStopsImmediately() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Bridge
        runBlocking { withContext(Dispatchers.Main.immediate) {
            val original=app.loadedPrefs().personal
            val known=app.prefs.value.shareContacts.firstOrNull()?.key
            val mock=object:TextClipboard{
                var text="PB fixture one";var listener:(()->Unit)?=null;var reads=0
                override fun read(manual:Boolean):String? {reads++;return text}
                override fun write(text:String):Boolean {this.text=text;listener?.invoke();return true}
                override fun watch(change:(()->Unit)?) {listener=change}
            }
            val clipboard=PersonalClipboard(app,mock)
            try {
                app.settings.edit {it.copy(personal=it.personal.copy(clipboard=true,clipboardPC=""))}
                app.prefs.first {it.personal.clipboard && it.personal.clipboardPC==""}
                assertNull(clipboard.read(true));assertEquals(0,mock.reads)
                clipboard.focus(true)
                assertEquals("PB fixture one",clipboard.read(true));assertTrue(runCatching {clipboard.phone("unknown fixture",true)}.isFailure)
                if(known!=null) {
                    clipboard.phone(known,true);assertEquals("PB fixture one",clipboard.phoneTick(known,null).s("text"))
                    mock.text="PB fixture two";mock.listener?.invoke()
                    assertEquals("PB fixture two",clipboard.phoneTick(known,null).s("text"))
                    clipboard.phoneTick(known,obj("text" to "PB reply Ω"));assertEquals("PB reply Ω",mock.text)
                    assertEquals("",clipboard.phoneTick(known,null).s("text"))
                }
                clipboard.focus(false);assertNull(mock.listener)
                val before=mock.reads;assertNull(clipboard.read(true));assertEquals(before,mock.reads)
                assertFalse(clipboard.write("PB blocked"));assertEquals("",clipboard.target.value)
            } finally {clipboard.end();app.settings.edit {it.copy(personal=original)}}
        } }
    }
    @Test fun cancellingEachFeatureLockWithGlobalVerificationOffBlocksSharing() {
        ActivityScenario.launch(ShareExperienceActivity::class.java).use { scenario ->
            lateinit var app:SharingApplication;scenario.onActivity {app=it.app}
            runBlocking { withContext(Dispatchers.Main.immediate) {
                val before=app.loadedPrefs()
                try {
                    app.settings.edit {it.copy(verifySending=false,verifyReceiving=false,personal=it.personal.copy(location=true,contact=true,clipboard=true,locationLock=true,contactLock=true,clipboardLock=true,clipboardPC=""))}
                    app.prefs.first {it.personal.contactLock && it.personal.locationLock && it.personal.clipboardLock && !it.verifySending && !it.verifyReceiving}
                    for(mode in listOf(PersonalMode.PIN,PersonalMode.CONTACT,PersonalMode.CLIP)) {
                        val attempt=async {app.personal.authorize(mode,"Synthetic cancellation check","fixture/"+mode.name,true)}
                        if(app.transferApproval.available()) {
                            withTimeout(7000){app.transferApproval.pending.first {it!=null}};delay(350);app.transferApproval.cancel()
                        }
                        assertFalse(attempt.await())
                    }
                } finally {app.settings.edit {it.copy(verifySending=before.verifySending,verifyReceiving=before.verifyReceiving,personal=before.personal)}}
            } }
        }
    }
    /** Opt-in interactive test. Only a genuine successful Android biometric can satisfy it. */
    @Test fun verifyPersonalFeatureWithGlobalVerificationOff() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("personalBiometric")=="witness")
        ActivityScenario.launch(ShareExperienceActivity::class.java).use { scenario ->
            lateinit var app:SharingApplication;scenario.onActivity {app=it.app}
            runBlocking { withContext(Dispatchers.Main.immediate) {
                val before=app.loadedPrefs()
                try {
                    app.settings.edit {it.copy(verifySending=false,verifyReceiving=false,personal=it.personal.copy(contact=true,contactLock=true))}
                    app.prefs.first {it.personal.contactLock && !it.verifySending && !it.verifyReceiving}
                    assertTrue(app.personal.authorize(PersonalMode.CONTACT,"Approve the synthetic contact-card check","synthetic-card"))
                } finally {app.settings.edit {it.copy(verifySending=before.verifySending,verifyReceiving=before.verifyReceiving,personal=before.personal)}}
            } }
        }
    }
}
