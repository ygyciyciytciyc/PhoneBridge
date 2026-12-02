package dev.localworkbench.phonebridge

import android.Manifest
import android.app.*
import android.content.*
import android.os.Build
import dev.localworkbench.sharing.R

internal object BackgroundFileNotices {
    const val CHANNEL="saved-phone-transfers"
    const val APPROVAL="saved-phone-approval"
    private const val ID=115
    fun channels(ctx:Context){
        val nm=ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL,"Background file transfers",NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(APPROVAL,"Approve a background transfer",NotificationManager.IMPORTANCE_DEFAULT))
    }
    fun visible(app:SharingApplication,channel:String=CHANNEL):Boolean {
        val nm=app.getSystemService(NotificationManager::class.java)
        return app.hasPermission(Manifest.permission.POST_NOTIFICATIONS) && nm.areNotificationsEnabled() &&
            nm.getNotificationChannel(channel)?.importance!=NotificationManager.IMPORTANCE_NONE
    }
    fun update(app:SharingApplication,d:TransferDetails,method:String) {
        if(!visible(app))return
        val nm=app.getSystemService(NotificationManager::class.java)
        val active=d.finishedAt==0L
        val percent=if(d.total>0)(d.bytes*100/d.total).coerceIn(0,100).toInt() else 0
        val ticket=app.transferApproval.notificationOperation.value?.takeIf{active && d.stage==TransferStage.CONNECTING}
        val text=if(ticket!=null)"Tap Verify to receive these files" else when(d.stage){
            TransferStage.CONNECTING->"Waiting for approval or connection"
            TransferStage.TRANSFERRING->listOfNotNull(method.takeIf{it.isNotBlank()},if(d.total>0)"$percent%" else null,bitRateText(d.bitsPerSecond)).joinToString(" · ")
            TransferStage.COMPLETE->"Verified and saved to your folders"
            TransferStage.STOPPED->d.message
        }
        val count=if(d.files.size==1)"1 file" else "${d.files.size} files"
        val title=when(d.stage) {
            TransferStage.COMPLETE->"Received $count from ${d.peer}"
            TransferStage.STOPPED->"Transfer stopped"
            else->"Receiving from ${d.peer}"
        }
        val builder=Notification.Builder(app,CHANNEL).setSmallIcon(R.drawable.share_link)
            .setContentTitle(title).setContentText(text).setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).setOngoing(active).setAutoCancel(!active)
        if(active) {
            val indeterminate=d.stage!=TransferStage.TRANSFERRING || d.total==0L
            if(Build.VERSION.SDK_INT>=36 && !indeterminate){
                builder.setStyle(Notification.ProgressStyle().setProgressSegments(listOf(Notification.ProgressStyle.Segment(100))).setProgress(percent))
                if(Build.VERSION.SDK_INT_FULL>=Build.VERSION_CODES_FULL.BAKLAVA_1)builder.setRequestPromotedOngoing(true)
                builder.setShortCriticalText("$percent%")
            }else builder.setProgress(100,percent,indeterminate)
            val action=Intent(app,FileNoticeAction::class.java).setIdentifier(d.id).putExtra("transfer",d.id)
            val stop=PendingIntent.getBroadcast(app,115,action,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null,"Cancel",stop).build())
        }
        val open=Intent(app,ShareExperienceActivity::class.java).setAction("dev.localworkbench.phonebridge.TRANSFERS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if(ticket==null)builder.setContentIntent(PendingIntent.getActivity(app,115,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else {
            val verify=FileApprovalActivity.action(app,ticket)
            builder.setContentIntent(verify).addAction(Notification.Action.Builder(null,"Verify",verify).build())
        }
        nm.notify(ID,builder.build())
    }
}
class FileNoticeAction:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent){
        val share=(context.applicationContext as SharingApplication).sharing
        val id=intent.getStringExtra("transfer") ?:return
        if(share.transfers.current.value?.let{it.id==id && it.finishedAt==0L}==true)share.cancel()
    }
}
