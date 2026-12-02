package dev.localworkbench.phonebridge.share
import android.net.wifi.p2p.*
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class) class PersonalFixtureMaintenance {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SharingApplication
    @Test fun clearSyntheticCardsPinsAndRestoreOffDefaults() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("personalCleanup")=="confirmed-originally-empty")
        runBlocking { app.settings.edit { old ->
            val p=old.personal
            fun synthetic(c:ContactCard?)=c==null || (c.name.isEmpty() || c.name.matches(Regex("PBFixtu[A-Za-z]{0,16}"))) && c.phone.isEmpty() && c.email.isEmpty() && c.note.isEmpty()
            check(synthetic(p.card) && synthetic(p.lastCard) && p.lastPin in setOf("","geo:0.125,-0.25","geo:0.125,-0.26"))
            check(!p.contactLock && !p.locationLock && !p.clipboardLock && p.clipboardPC.isEmpty())
            old.copy(personal=PersonalPrefs())
        } }
    }
    @Test fun releaseOnlyUserAuthorizedIdleOwnerGroup() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("personalReleaseIdle")=="explicit-user-approval")
        runBlocking { withContext(Dispatchers.Main.immediate) {
            check(!app.personalCallInProgress && !app.sharing.fileRadioInUse && !app.link.authenticated)
            val manager=app.getSystemService(WifiP2pManager::class.java);val c=manager.initialize(app,Looper.getMainLooper(),null)
            suspend fun group():WifiP2pGroup?=withTimeout(3500) { suspendCancellableCoroutine { wait ->manager.requestGroupInfo(c){if(wait.isActive)wait.resume(it)} } }
            try {
                val g=group() ?:return@withContext
                check(g.isGroupOwner && g.clientList.isEmpty())
                val removed=withTimeout(4000){suspendCancellableCoroutine<Boolean> { wait -> manager.removeGroup(c,object:WifiP2pManager.ActionListener{
                    override fun onSuccess(){if(wait.isActive)wait.resume(true)}
                    override fun onFailure(reason:Int){if(wait.isActive)wait.resume(false)}
                }) }}
                assertTrue(removed);withTimeout(7500){while(group()?.networkName==g.networkName)delay(150)}
            } finally { c.close() }
        } }
    }
}
