package dev.localworkbench.phonebridge.share

import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The UI receives an ordinary Android SEND. Only encrypted invitations leave each handset via the host fixture. */
@RunWith(AndroidJUnit4::class) class PersonalPinFlowTest {
    @Test fun shareSheetToSavedPhoneDeliversOnlyTheChosenPin() {
        val role=InstrumentationRegistry.getArguments().getString("peerRole");assumeTrue(role in setOf("offer","answer"))
        val sender=role=="offer";val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val app=ctx.applicationContext as SharingApplication;val uri="geo:0.125,-0.26"
        val dir=File(ctx.cacheDir,"qa-direct-location").apply {mkdirs()}
        fun send(name:String,data:String) {File(dir,name+".tmp").apply { writeText(data);check(renameTo(File(dir,name))) }}
        suspend fun get(name:String):String=withTimeout(85_000) {val f=File(dir,name);while(!f.exists())delay(100);f.readText()}
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val intent=Intent(ctx,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("personalPage","LOCATION")
        val activity=instrumentation.startActivitySync(intent) as ShareExperienceActivity
        try {
            if(sender)instrumentation.runOnMainSync { activity.startActivity(Intent(ctx,ShareExperienceActivity::class.java)
                .setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,uri).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
            val start=runBlocking {app.loadedPrefs()}
            try {
                runBlocking {
                    app.settings.edit {it.copy(personal=it.personal.copy(location=true,locationLock=false),verifySending=false,verifyReceiving=false)}
                    app.prefs.first {it.personal.location && !it.personal.locationLock && !it.verifyReceiving && !it.verifySending}
                    send("public.out",ShareKeys.publicKey);val other=get("public.in")
                    val peer=app.prefs.value.shareContacts.single { it.key==other }
                    val noGpsChange=app.personal.location.permitted()
                    suspend fun open(link:String) {
                        withContext(Dispatchers.Main) { activity.startActivity(Intent(activity,ShareExperienceActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                        withTimeout(7000){app.personal.incomingLink.first {it==link}}
                        withContext(Dispatchers.Main) {app.personal.openRemote()}
                    }
                    if(sender) {
                        withTimeout(7000){app.personal.pin.first {it==uri}}
                        withContext(Dispatchers.Main){app.personal.arm(PersonalMode.PIN);app.personal.remote(peer)}
                        val invite=withTimeout(45_000){app.personal.location.view.first {it.pinOnly && it.invitation.isNotEmpty()}}.invitation
                        assertFalse(invite.contains(uri));send("offer.out",invite)
                        open(get("answer.in"))
                        withTimeout(60_000){app.personal.location.view.first {it.id.isEmpty() && it.status.startsWith("Map pin delivered")}}
                    } else {
                        open(get("offer.in"))
                        withTimeout(7000){app.personal.approval.first {it.startsWith("Accept map pin")}}
                        withContext(Dispatchers.Main){app.personal.respond(true)}
                        val reply=withTimeout(45_000){app.personal.location.view.first {it.pinOnly && it.invitation.isNotEmpty()}}.invitation
                        send("answer.out",reply)
                        withTimeout(60_000){app.personal.location.view.first {it.id.isEmpty() && it.status.startsWith("Map pin received")}}
                        assertEquals(uri,app.settings.flow.first().personal.lastPin)
                    }
                    assertEquals(noGpsChange,app.personal.location.permitted());delay(700)
                }
            } finally {runBlocking {
                withContext(Dispatchers.Main){app.personal.endLocation()}
                app.settings.edit {it.copy(personal=start.personal,verifySending=start.verifySending,verifyReceiving=start.verifyReceiving)}
                dir.listFiles()?.forEach {it.delete()}
            }}
        } finally {instrumentation.runOnMainSync {if(!activity.isFinishing)activity.finish()}}
    }
}
