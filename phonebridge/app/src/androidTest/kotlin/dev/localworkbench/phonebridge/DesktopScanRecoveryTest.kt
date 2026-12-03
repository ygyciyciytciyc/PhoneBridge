package dev.localworkbench.phonebridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.content.Intent
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in hardware test. Retire only Companion's own scan, as observed on the S26. */
class DesktopScanRecoveryTest {
    @Test @SuppressLint("MissingPermission")
    fun renewsSilentlyStoppedScanAndRecognizesTheSameDesktop() {
        val ins = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("desktopScanRecovery") == "yes")
        val app = ins.targetContext.applicationContext as Bridge
        val prefs = runBlocking { app.loadedPrefs() }
        val saved = checkNotNull(prefs.peer)
        val peer = saved.discoveryId
        val dropGroup = InstrumentationRegistry.getArguments().getString("dropDesktopGroup") == "yes"
        check(prefs.enabled && prefs.bluetoothDiscovery == BluetoothDiscovery.BACKGROUND)
        val dashboard = ins.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        runBlocking(Dispatchers.Main) {
            check(!app.personalCallInProgress && !app.sharing.fileRadioInUse)
            withTimeout(175_000) { app.link.ui.first { it.authenticated && app.link.wifi.route?.owner == true } }
            check(dashboard.moveTaskToBack(true))
            withTimeout(60_000) { app.sharing.bluetoothNearby.first { peer in it } }
            // Reflect on our own objects so the installed app exposes no test controls.
            val radio = app.sharing.javaClass.getDeclaredField("bluetooth").apply { isAccessible = true }.get(app.sharing)
            val field = radio.javaClass.getDeclaredField("activeScan").apply { isAccessible = true }
            val original = checkNotNull(field.get(radio) as? ScanCallback)
            val scanner = checkNotNull(app.getSystemService(BluetoothManager::class.java).adapter.bluetoothLeScanner)
            scanner.stopScan(original)
            val start = SystemClock.elapsedRealtime()
            if (dropGroup) {
                dropPairedGroup(app, saved)
                withTimeout(20_000) {
                    while (app.link.authenticated || app.link.wifi.route != null) delay(100)
                }
            }
            withTimeout(50_000) { app.sharing.bluetoothNearby.first { peer !in it } }
            withTimeout(155_000) {
                while (field.get(radio) == null || field.get(radio) === original) delay(250)
                app.sharing.bluetoothNearby.first { peer in it }
                app.link.ui.first { it.authenticated && app.link.wifi.route?.owner == true }
            }
            Log.i("PhoneBridgeScanTest", "Saved desktop recovered after ${SystemClock.elapsedRealtime() - start} ms, direct group dropped=$dropGroup")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun dropPairedGroup(app: Bridge, peer: Peer) {
        val wifi = app.getSystemService(WifiP2pManager::class.java)
        val ch = checkNotNull(wifi.initialize(app, app.mainLooper, null))
        try {
            val info = CompletableDeferred<WifiP2pGroup?>()
            wifi.requestGroupInfo(ch) { info.complete(it) }
            val group = checkNotNull(withTimeout(5000) { info.await() })
            val name = ShareKeys.mac(ShareKeys.raw(peer.discoveryKey), "desktop/phone-group/ssid").hexShare().take(14).uppercase()
            check(group.isGroupOwner && group.networkName == "DIRECT-${name.take(2)}-PBPH${name.drop(2)}")
            check(group.`interface` == app.link.wifi.route?.iface && app.link.authenticated)
            check(!app.personalCallInProgress && !app.sharing.fileRadioInUse)
            val gone = CompletableDeferred<Boolean>()
            wifi.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { gone.complete(true) }
                override fun onFailure(reason: Int) { gone.complete(false) }
            })
            check(withTimeout(5000) { gone.await() })
        } finally { ch.close() }
    }
}
