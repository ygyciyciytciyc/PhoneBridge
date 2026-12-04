package dev.localworkbench.phone

import android.app.*
import android.content.*
import android.net.Uri
import kotlinx.coroutines.launch
import android.telecom.*
import android.telephony.TelephonyManager

class Screening:CallScreeningService(){
    override fun onScreenCall(d:Call.Details){
        if(d.callDirection!=Call.Details.DIRECTION_INCOMING)return
        val app=application as PhoneApp
        app.main.launch {
            val decision = app.spam.screen(app, d, inDialer = false)
            respondToCall(d, CallResponse.Builder().setDisallowCall(decision.reject).setRejectCall(decision.reject)
                .setSkipCallLog(false).setSkipNotification(false).build())
        }
    }
}
class PhoneAlerts:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
    val app=c.applicationContext as PhoneApp
    val vm=i.action==TelephonyManager.ACTION_SHOW_VOICEMAIL_NOTIFICATION
    val n=c.getSystemService(NotificationManager::class.java)
    n.createNotificationChannel(NotificationChannel("missed","Missed calls and voicemail",NotificationManager.IMPORTANCE_DEFAULT).apply{setShowBadge(true)})
    val count=if(vm)i.getIntExtra(TelephonyManager.EXTRA_NOTIFICATION_COUNT,-1) else i.getIntExtra(TelecomManager.EXTRA_NOTIFICATION_COUNT,1)
    val id=if(vm)7802 else 7801
    if(count==0){n.cancel(id);return}
    val intent=Intent(c,MainActivity::class.java).setAction(if(vm)"dev.localworkbench.phone.voicemail" else "dev.localworkbench.phone.recents")
    val open=PendingIntent.getActivity(c,id,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    n.notify(id,Notification.Builder(c,"missed").setSmallIcon(if(vm)R.drawable.i_mail else R.drawable.i_call)
        .setContentTitle(if(vm)"Voicemail" else if(count>1)"$count missed calls" else "Missed call")
        .setContentText(if(vm)"Open voicemail" else "View recent calls").setCategory(if(vm)Notification.CATEGORY_MESSAGE else Notification.CATEGORY_MISSED_CALL)
        .setNumber(count.coerceAtLeast(1)).setAutoCancel(true).setContentIntent(open).setVisibility(Notification.VISIBILITY_PRIVATE).build())
}}
