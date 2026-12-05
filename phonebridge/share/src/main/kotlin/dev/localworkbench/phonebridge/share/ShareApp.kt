package dev.localworkbench.phonebridge.share

import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

private const val COMPANION = "dev.localworkbench.phonebridge"

class ShareApp : SharingApplication() {
    val companionActivity = ComponentName(COMPANION, ShareExperienceActivity::class.java.name)
    override val ownsShareDiscovery get() = !companionAvailable()
    fun companionAvailable(): Boolean = packageManager.checkSignatures(packageName, COMPANION) == PackageManager.SIGNATURE_MATCH &&
        runCatching { packageManager.getActivityInfo(companionActivity, 0).let { it.enabled && it.exported && it.permission == COMPANION + ".permission.SHARE_UI" } }.getOrDefault(false)

    fun chooseEngine(): Boolean {
        val delegate = companionAvailable()
        val card = ComponentName(this, ShareCardService::class.java)
        val state = if (delegate) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        for(component in listOf(card,ComponentName(this, ClipboardKeyboard::class.java))) {
            if (packageManager.getComponentEnabledSetting(component) != state)
                packageManager.setComponentEnabledSetting(component,state,PackageManager.DONT_KILL_APP)
        }
        if (delegate) {
            stopService(Intent(this, ShareConnectionService::class.java))
            stopService(Intent(this, ShareDiscoveryService::class.java))
        }
        return delegate
    }

    private fun startConnection() { startForegroundService(Intent(this, ShareConnectionService::class.java)) }
    override fun pair(i: Invitation) {
        if (!localNetworkAllowed || companionAvailable()) return
        startConnection()
        link.pair(i)
    }
    override fun recover() {
        scope.launch { val p = settings.flow.first()
            if (p.enabled && p.peer != null && localNetworkAllowed && !companionAvailable()) startConnection()
        }
    }
    override fun onAuthenticated() {
        link.send(Frame("device.connected", obj("name" to Build.MODEL, "protocol" to 1)))
        refresh()
    }
    override fun refresh() {
        if(link.authenticated)link.send(Frame("device.capabilities", obj("files" to true,"dial" to false,"recordBackup" to recordBackups.capability(), "recordRestore" to recordBackups.capability(true), "maxFiles" to prefs.value.fileLimit)))
        if (link.authenticated) {
            val battery=registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level=battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1) ?: -1
            val scale=battery?.getIntExtra(BatteryManager.EXTRA_SCALE,0) ?: 0
            link.send(Frame("device.status", obj("model" to Build.MODEL,"network" to "wifi","transport" to "wifi-p2p",
                "battery" to (if(level>=0 && scale>0)100*level/scale else null),
                "charging" to getSystemService(BatteryManager::class.java).isCharging,
                "wifiStandard" to link.wifi.radio, "wifiFrequencyMHz" to link.wifi.frequency, "latencyMs" to link.ui.value.latency)))
        }
    }
    override fun onLinkLost() = sharing.desktopLost()
    override fun command(f: Frame, peer: String, gen: Int) {
        if (!link.current(peer, gen)) return
        val accepted = f.type == "device.status.request"
        if (accepted) refresh()
        if (f.ack) link.send(ProtocolManager.reply(f, accepted))
    }
}
class ShareConnectionService : Service() {
    private val app get() = application as ShareApp
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("share-connection","Desktop file sharing",NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, ShareLauncher::class.java), PendingIntent.FLAG_IMMUTABLE)
        startForeground(112, Notification.Builder(this,"share-connection").setSmallIcon(dev.localworkbench.sharing.R.drawable.share_link)
            .setContentTitle("PhoneBridge Share").setContentText("Desktop file sharing is enabled").setContentIntent(open).setOngoing(true).build(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (app.companionAvailable()) { stopSelf(); return START_NOT_STICKY }
        app.scope.launch { app.link.start(app.settings.flow.first().active) }
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { app.link.stop(); super.onDestroy() }
}
class CompanionInstalled : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED, Intent.ACTION_PACKAGE_REMOVED) &&
            intent.data?.schemeSpecificPart == COMPANION) (context.applicationContext as ShareApp).chooseEngine()
    }
}
class ShareLauncher : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as ShareApp
        val target = Intent().setComponent(if (app.chooseEngine()) app.companionActivity else ComponentName(this, ShareExperienceActivity::class.java))
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> runCatching { ShareSelection.read(this, intent).applyTo(target, intent.type) }
                .onFailure { android.widget.Toast.makeText(this, (it as? FileCountExceeded)?.message ?: "These files could not be opened", android.widget.Toast.LENGTH_LONG).show() }
            Intent.ACTION_VIEW -> if (intent.data?.scheme == "phonebridge" && intent.data?.host in setOf("pair","location")) {
                target.action = Intent.ACTION_VIEW; target.data = intent.data
            }
        }
        try { startActivity(target) } finally { finish() }
    }
}
