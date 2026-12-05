package dev.localworkbench.phonebridge.share

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Optional, temporary enrollment through the same private QR contents and pairing flow as the UI. */
@RunWith(AndroidJUnit4::class)
class DesktopRosterDeviceTest {
    @Test fun joinRunningDesktopGroup() {
        val tag=InstrumentationRegistry.getArguments().getString("rosterFixture").orEmpty()
        assumeTrue(tag.matches(Regex("PBgroup[0-9a-f]{12}")))
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SharingApplication
        val offer=File(app.cacheDir,tag+".invite")
        val finish=File(app.cacheDir,tag+".finish")
        val invite=try { Invitation.parse(offer.readText()) } finally { offer.delete() }
        check(invite.peer.groupName.isNotEmpty())
        ActivityScenario.launch(ShareExperienceActivity::class.java).use {
            runBlocking {withContext(Dispatchers.Main.immediate){
                val before=app.loadedPrefs()
                check(before.peers.none{it.id==invite.peer.id} && !app.link.authenticated && !app.personalCallInProgress)
                try {
                    app.pair(invite)
                    check(withTimeoutOrNull(85_000){app.link.ui.first{it.authenticated};true}==true) {
                        "Second phone did not authenticate: "+app.link.wifi.message.value
                    }
                    val route=requireNotNull(app.link.wifi.route)
                    check(!route.owner && route.host.hostAddress==DirectWifi.HOST && route.iface.startsWith("p2p"))
                    check(app.link.peerId==invite.peer.id)
                    android.util.Log.i("PBDesktopRoster","$tag authenticated client on "+route.iface)
                    withTimeout(60_000){while(!finish.exists())delay(150)}
                } finally {
                    app.link.stop()
                    val released=app.link.wifi.leaveJoinedGroup(invite.peer)
                    app.settings.edit { p->p.copy(peers=p.peers.filter{it.id!=invite.peer.id},active=before.active,enabled=before.enabled) }
                    finish.delete()
                    if(before.enabled)app.recover()
                    check(released){"Could not release the temporary desktop association"}
                }
            }}
        }
    }
}
