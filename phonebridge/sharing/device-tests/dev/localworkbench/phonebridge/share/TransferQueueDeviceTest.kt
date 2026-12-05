package dev.localworkbench.phonebridge.share

import android.app.job.JobScheduler
import android.content.Intent
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.UUID

class TransferQueueDeviceTest {
    private val ins get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=ins.targetContext.applicationContext as SharingApplication

    @Test fun persistedSelectionAndControls() {
        val args=InstrumentationRegistry.getArguments()
        val phase=args.getString("queueFixture")
        assumeTrue(phase=="seed" || phase=="recover")
        val tag="PB-queue-"+UUID.fromString(args.getString("fixtureId"))
        val payload=(tag+"/durable selection").toByteArray()
        val hash=MessageDigest.getInstance("SHA-256").digest(payload).hexShare()
        val marker=app.cacheDir.resolve(tag+".id")
        val p=runBlocking{app.loadedPrefs()}
        if(phase=="seed"){
            val pc=requireNotNull(p.peer)
            val src=app.cacheDir.resolve(tag+".bin");src.writeBytes(payload)
            try{runBlocking(Dispatchers.Main){
                val meta=FileMeta(src.name,src.length(),"application/octet-stream",hash)
                val id=app.transferQueue.enqueue(QueueTarget(QueueDestination.DESKTOP,pc.id,pc.name,pc.id,pc.pin),
                    QueuePriority.HIGH,QueueTiming.AT,System.currentTimeMillis()+86_400_000,emptyList(),listOf(ShareSource(meta,src)))
                marker.writeText(id)
                check(app.getSystemService(JobScheduler::class.java).allPendingJobs.any{it.service.className==TransferQueueJob::class.java.name && it.isPersisted})
            }}finally{src.delete()}
            return
        }
        val id=marker.readText()
        val activity=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun capture(name:String){
            ins.waitForIdleSync()
            val root=requireNotNull(ins.uiAutomation.rootInActiveWindow)
            check(root.packageName==app.packageName)
            val labels=mutableListOf<String>()
            fun tree(node:AccessibilityNodeInfo){
                node.text?.let{labels.add(it.toString())}
                for(i in 0 until node.childCount)node.getChild(i)?.let(::tree)
            }
            tree(root);app.cacheDir.resolve("queue-$name.txt").writeText(labels.joinToString("\n"))
            val shot=requireNotNull(ins.uiAutomation.takeScreenshot())
            try{app.cacheDir.resolve("queue-$name.png").outputStream().use{shot.compress(Bitmap.CompressFormat.PNG,100,it)}}
            finally{shot.recycle()}
        }
        suspend fun click(label:String){
            withTimeout(15000){
                var node=ins.shareNode(label)
                while(node==null){delay(150);node=ins.shareNode(label)}
                check(generateSequence(node){it.parent}.first{it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
        }
        try{runBlocking{
            val row=withTimeout(6000){app.transferQueue.rows.first{rows->rows.any{it.id==id}}}.first{it.id==id}
            check(row.priority==QueuePriority.HIGH && !row.started && row.review.isEmpty())
            val file=app.noBackupFilesDir.resolve("transfer-queue/$id/0")
            check(file.readBytes().contentEquals(payload))
            click("Transfer queue");withTimeout(8000){while(ins.shareNode("Choose files to queue")==null)delay(100)}
            capture("screen");click("Transfer policies")
            withTimeout(8000){while(ins.shareNode("Pause during thermal throttling")==null)delay(100)}
            capture("policies");click("Save policies")
            withTimeout(8000){while(ins.shareNode("Choose files to queue")==null)delay(100)}
            check(app.prefs.value.transferPolicy==p.transferPolicy)
        }}finally{
            ins.runOnMainSync{app.transferQueue.remove(id);activity.finish()}
            marker.delete()
        }
    }
}
