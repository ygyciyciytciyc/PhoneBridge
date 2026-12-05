package dev.localworkbench.phonebridge

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.launch

class ShareDiscoveryService : Service() {
    companion object {
        internal fun eligible(app: SharingApplication, prefs: Prefs) =
            prefs.shareName.isNotBlank() && app.ownsShareDiscovery && (
                (prefs.bluetoothDiscovery == BluetoothDiscovery.BACKGROUND && prefs.hasSharePeers && app.localNetworkAllowed &&
                    app.hasPermission(Manifest.permission.NEARBY_WIFI_DEVICES) && ShareBluetooth.permissions.all(app::hasPermission)) ||
                (prefs.backgroundFiles && prefs.shareContacts.isNotEmpty() && BackgroundFileNotices.visible(app) && BluetoothFileRadio.permissions.all(app::hasPermission)))

        internal fun start(app: SharingApplication) = try {
            app.startForegroundService(Intent(app, ShareDiscoveryService::class.java)) != null
        } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }
    }
    private val app get() = application as SharingApplication

    override fun onCreate() {
        super.onCreate()
        val channel = "saved-share-discovery"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Saved device discovery", NotificationManager.IMPORTANCE_LOW))
        val intent = Intent(this, ShareExperienceActivity::class.java).putExtra(ShareExperienceActivity.OPEN_SETTINGS, true)
        val open = PendingIntent.getActivity(this, 113, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(this, channel).setSmallIcon(dev.localworkbench.sharing.R.drawable.share_devices)
            .setContentTitle("PhoneBridge Share").setContentText(if(app.prefs.value.backgroundFiles)"Listening for files from saved phones" else "Available to saved devices over Bluetooth")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).build()
        startForeground(113, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        app.scope.launch {
            if (eligible(app, app.loadedPrefs())) app.sharing.discoveryService(true)
            else stopSelf(startId)
        }
        return START_STICKY
    }
    override fun onDestroy() { app.sharing.discoveryService(false); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}

class ShareDiscoveryResume : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val clockChanged=intent.action in setOf(Intent.ACTION_TIME_CHANGED,Intent.ACTION_TIMEZONE_CHANGED)
        if (!clockChanged && intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        val app = context.applicationContext as SharingApplication
        val pending = goAsync()
        app.scope.launch {
            try {
                val prefs=app.loadedPrefs()
                if(!clockChanged){
                    if (ShareDiscoveryService.eligible(app, prefs)) ShareDiscoveryService.start(app)
                    FileFolderSync.resume(app,prefs)
                }
                app.transferQueue.restoreWake()
            } finally { pending.finish() }
        }
    }
}
