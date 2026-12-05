package dev.localworkbench.phonebridge

import android.Manifest.permission.*
import android.app.*
import android.content.*
import android.net.*
import android.os.*
import android.telephony.*
import kotlinx.serialization.json.*

class DeviceStatusManager(private val app: Bridge) {
    private val cm=app.getSystemService(ConnectivityManager::class.java)
    private val appVersion by lazy { app.packageManager.getPackageInfo(app.packageName, 0).versionName }
    private var on=false
    private var phone: TelephonyCallback?=null
    private var signal: Int?=null
    private val receiver=object: BroadcastReceiver() {
        override fun onReceive(c:Context,i:Intent) { app.scope.launchMain { if(on) {
            app.refresh()
            if(i.action in setOf(Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT)) app.notifications?.resync()
        } } }
    }
    private val network=object: ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n:Network,c:NetworkCapabilities) { app.scope.launchMain { if(on) app.refresh() } }
        override fun onLost(n:Network) { app.scope.launchMain { if(on) app.refresh() } }
    }
    fun start() {
        if (!on) {
            on=true
            val filter=IntentFilter().apply { listOf(Intent.ACTION_BATTERY_CHANGED,Intent.ACTION_SCREEN_ON,Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_USER_PRESENT,NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED).forEach(::addAction) }
            app.registerReceiver(receiver,filter,Context.RECEIVER_EXPORTED)
            cm.registerDefaultNetworkCallback(network)
        }
        phonePermission()
    }
    fun phonePermission() {
        val tm=app.getSystemService(TelephonyManager::class.java)
        if (!on || !app.prefs.value.calls || !app.permissions.has(READ_PHONE_STATE)) {
            phone?.let { runCatching { tm.unregisterTelephonyCallback(it) }; app.calls.resetNetworkObservation() }
            phone=null; signal=null; return
        }
        if(phone!=null) return
        val cb=object: TelephonyCallback(),TelephonyCallback.CallStateListener,TelephonyCallback.SignalStrengthsListener {
            override fun onCallStateChanged(state:Int) { app.calls.telephony(state) }
            override fun onSignalStrengthsChanged(s:SignalStrength) { signal=s.level; app.refresh() }
        }
        if(runCatching { tm.registerTelephonyCallback(app.mainExecutor,cb) }.isSuccess) phone=cb
    }
    fun stop() {
        if(!on) return
        on=false; phonePermission(); runCatching { app.unregisterReceiver(receiver) }; runCatching { cm.unregisterNetworkCallback(network) }
    }
    fun simId(handle:android.telecom.PhoneAccountHandle?):String? {
        if(handle==null || app.checkSelfPermission(READ_PHONE_STATE)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return null
        return runCatching { app.getSystemService(TelephonyManager::class.java).getSubscriptionId(handle) }
            .getOrNull()?.takeIf(SubscriptionManager::isValidSubscriptionId)?.toString()
    }
    fun snapshot(): JsonObject {
        val battery=app.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val scale=battery?.getIntExtra(BatteryManager.EXTRA_SCALE,100) ?: 100
        val level=battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1) ?: -1
        val net=cm.getNetworkCapabilities(cm.activeNetwork)
        val network=when { net==null->"offline"; net.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)->"wifi"
            net.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)->"mobile"; else->"other" }
        val subs=if(app.prefs.value.calls && app.checkSelfPermission(READ_PHONE_STATE)==android.content.pm.PackageManager.PERMISSION_GRANTED) runCatching {
            app.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().map {
                obj("id" to it.subscriptionId,"slot" to it.simSlotIndex,"carrier" to it.carrierName?.toString()) }
        }.getOrDefault(emptyList()) else emptyList()
        return obj("model" to Build.MODEL,"android" to Build.VERSION.RELEASE,"api" to Build.VERSION.SDK_INT,"version" to appVersion,
            "queueConditions" to app.desktopQueueConditions(),"protocol" to 1,"battery" to if (scale>0 && level>=0) level*100/scale else null,
            "plugged" to battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED,0),"charging" to app.getSystemService(BatteryManager::class.java).isCharging,
            "screen" to app.getSystemService(PowerManager::class.java).isInteractive,"locked" to app.getSystemService(KeyguardManager::class.java).isDeviceLocked,
            "network" to (if(app.link.wifi.route!=null) "wifi" else network),"transport" to "wifi-p2p",
            "desktopMode" to app.prefs.value.desktopMode,"wifiStandard" to app.link.wifi.radio,"wifiFrequencyMHz" to app.link.wifi.frequency,
            "hfp" to (app.link.authenticated && app.link.desktop?.hfp == true),
            "audio" to (app.link.authenticated && app.link.desktop?.voiceActive == true &&
                app.calls.live.value.values.any { it.provider == "cellular" && it.state == Phase.ACTIVE &&
                    it.audioRoute in setOf("bluetooth","desktop") }),
            "dnd" to app.getSystemService(NotificationManager::class.java).currentInterruptionFilter,"sim" to JsonArray(subs),"signal" to signal,
            "route" to app.route.value.name,"latencyMs" to app.link.ui.value.latency)
    }
}
