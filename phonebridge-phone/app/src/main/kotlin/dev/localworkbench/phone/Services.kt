package dev.localworkbench.phone

import android.app.*
import android.content.*
import android.net.Uri
import android.provider.BlockedNumberContract
import android.telecom.*
import android.telephony.TelephonyManager

class Screening:CallScreeningService(){
    override fun onScreenCall(d:Call.Details){
        if(d.callDirection!=Call.Details.DIRECTION_INCOMING)return
        val app=application as PhoneApp
        val n=d.handle?.takeIf{it.scheme=="tel"}?.schemeSpecificPart.orEmpty()
        val p=app.book.prefs
        val protected=d.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) || d.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) || app.emergency(n)
        val private=d.handlePresentation in setOf(TelecomManager.PRESENTATION_RESTRICTED,TelecomManager.PRESENTATION_UNKNOWN,TelecomManager.PRESENTATION_UNAVAILABLE)
        val level=app.book.reputation(n)?.level?:0
        val cutoff=when(p.getString("spamMode","Warn")){"Block high risk"->2;"Block known spam"->1;else->3}
        val block=!protected && ((private && p.getBoolean("blockPrivate",false)) || level>=cutoff)
        respondToCall(d,CallResponse.Builder().setDisallowCall(block).setRejectCall(block).setSkipCallLog(false).setSkipNotification(false).build())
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
