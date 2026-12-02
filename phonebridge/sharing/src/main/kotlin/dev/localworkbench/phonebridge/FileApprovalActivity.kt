package dev.localworkbench.phonebridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/** This notification target has no app UI or navigation. Only the system strong-biometric
 * sheet is shown. A stale notification can never authorize a later transfer. */
class FileApprovalActivity:ComponentActivity() {
    companion object {
        fun action(ctx:android.content.Context,token:String):android.app.PendingIntent {
            val i=android.content.Intent(ctx,FileApprovalActivity::class.java).setIdentifier(token).putExtra("operation",token)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            return android.app.PendingIntent.getActivity(ctx,108,i,android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
    private val gate get()=(application as SharingApplication).transferApproval
    private val token get()=intent.getStringExtra("operation").orEmpty()
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        if(token.isEmpty() || token!=gate.notificationOperation.value){finish();return}
        lifecycleScope.launch { gate.notificationOperation.collect { if(it!=token)finish() } }
    }
    override fun onResume(){super.onResume();if(token.isNotEmpty() && token==gate.notificationOperation.value)gate.resumed(this) else finish()}
    override fun onPause(){gate.paused(this);super.onPause()}
    override fun onStop(){gate.stopped(this);super.onStop()}
}
