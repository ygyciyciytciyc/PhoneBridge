package dev.localworkbench.phonebridge

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.service.notification.Condition
import android.service.notification.ZenPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class CompanionService: Service() {
    private val bridge get() = application as Bridge
    override fun onCreate() {
        super.onCreate()
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("connection","Desktop connection",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,CompanionService::class.java).setAction("disconnect"),PendingIntent.FLAG_IMMUTABLE)
        val note=Notification.Builder(this,"connection").setSmallIcon(R.drawable.ic_device).setContentTitle("PhoneBridge")
            .setContentText("Desktop connection enabled").setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null,"Disconnect",stop).build()).build()
        startForeground(23,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }
    override fun onStartCommand(i:Intent?,flags:Int,id:Int):Int {
        if(i?.action=="disconnect") { bridge.disable(); return START_NOT_STICKY }
        bridge.scope.launch { val p=bridge.settings.flow.first()
            if(p.enabled || bridge.pendingPair) { bridge.status.start(); bridge.link.start(p.active); bridge.sync.watch() } else stopSelf() }
        return START_STICKY
    }
    override fun onDestroy() { bridge.link.stop(); bridge.status.stop(); bridge.sync.stop(); super.onDestroy() }
    override fun onBind(i:Intent):IBinder?=null
}
class RecoveryManager: BroadcastReceiver() {
    override fun onReceive(c:Context,i:Intent) {
        if(i.action !in setOf(Intent.ACTION_BOOT_COMPLETED,Intent.ACTION_USER_UNLOCKED,Intent.ACTION_MY_PACKAGE_REPLACED)) return
        val task=goAsync(); val b=c.applicationContext as Bridge
        b.scope.launch { try { b.recoverNow() } finally { task.finish() } }
    }
}
class InterruptionManager(private val app: Bridge) {
    // Requires a verified locked-call + process-death + disconnect recovery run on this handset.
    val exclusiveValidated=false
    private val manager=app.getSystemService(NotificationManager::class.java)
    private val uri=Uri.parse("condition://dev.localworkbench.phonebridge/desktop")
    suspend fun deactivate() {
        val id=app.settings.flow.first().zenId
        if(id.isEmpty() || !app.permissions.policy) return
        runCatching { val rule=manager.getAutomaticZenRule(id)
            if(rule?.conditionId==uri) manager.setAutomaticZenRuleState(id,Condition(uri,"Desktop unavailable",Condition.STATE_FALSE)) }
    }
    suspend fun activate():Boolean {
        if(!exclusiveValidated || app.route.value!=Route.DESKTOP_EXCLUSIVE || !app.permissions.policy) return false
        val policy=ZenPolicy.Builder().allowCalls(ZenPolicy.PEOPLE_TYPE_STARRED).allowRepeatCallers(true)
            .showFullScreenIntent(false).showPeeking(false).showInAmbientDisplay(false).build()
        val stored=app.settings.flow.first().zenId
        val id=stored.takeIf { it.isNotBlank() && manager.getAutomaticZenRule(it)?.conditionId==uri } ?:
            manager.addAutomaticZenRule(AutomaticZenRule.Builder("PhoneBridge desktop calls",uri)
                .setZenPolicy(policy).setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                .setType(AutomaticZenRule.TYPE_OTHER).build()) ?: return false
        app.settings.edit { it.copy(zenId=id) }
        manager.setAutomaticZenRuleState(id,Condition(uri,"Desktop available",Condition.STATE_TRUE))
        return true
    }
}
