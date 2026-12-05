package dev.localworkbench.phonebridge.share

import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.UUID

/** Opt-in USB-controlled test. Only query or remove files generated for this specific run. */
class BatchFileDeviceTest {
    @Test fun savedPhonesDeliverTheWholeSelection() {
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        val role=args.getString("batchRole");assumeTrue(role in setOf("send","receive"))
        val tx=role=="send";val tag="PB-batch-"+UUID.fromString(args.getString("batchId"))
        val count=requireNotNull(args.getString("batchCount")?.toIntOrNull()).also {require(it in 1..SHARE_MAX_FILES)}
        val queued=args.getString("batchQueued")=="yes"
        val overnight=args.getString("batchOvernight")=="yes"
        var queuedId=""
        val tap=args.getString("batchTransport")=="nfc"
        val slow=args.getString("batchTransport")=="bluetooth"
        val mode=if(slow) PhoneFileTransport.ALWAYS else PhoneFileTransport.DIRECT
        val app=ins.targetContext.applicationContext as SharingApplication;val p=runBlocking{app.loadedPrefs()}
        val peer=p.shareContacts.single { digest(it.key.toByteArray())==args.getString("batchPeer") }
        check(!app.personalCallInProgress && !app.sharing.ui.value.busy && app.sharing.fileAccess)
        check(p.shareName.isNotBlank() && (if(tx) !p.verifySending else !p.verifyReceiving)) {"This unattended fixture requires verification to already be off for this direction"}
        check(!p.fileRoutes.containsKey("pbbatch")) {"A custom rule owns the test extension"}
        val resolver=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        fun name(i:Int)="$tag-$i.pbbatch"
        fun data(i:Int)=(tag+"/"+i).toByteArray()
        fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).hexShare()
        val names=(0 until count).associateBy(::name);val src=mutableListOf<Uri>()
        fun output():Map<String,Uri> = buildMap {
            resolver.query(coll,arrayOf("_id","_display_name"),"_display_name GLOB ? AND owner_package_name=? AND is_pending=0 AND relative_path=?",
                arrayOf("$tag-*.pbbatch",app.packageName,"Download/"),null)!!.use { c->while(c.moveToNext()){
                val n=c.getString(1);if(n in names)put(n,ContentUris.withAppendedId(coll,c.getLong(0)))
            }}
        }
        val ui=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        try {runBlocking {
            val limit=maxOf(p.fileLimit,count)
            app.settings.edit {it.copy(maxFiles=limit,phoneFileTransport=mode,internetFileHandoff=false)}
            withTimeout(12_000){app.prefs.first {it.fileLimit==limit && !it.internetFileHandoff && it.phoneFileTransport==mode};while(!ui.resumed)delay(100)}
            if(tx){
                repeat(count){i->
                    val u=requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
                        put("_display_name",name(i));put("mime_type","application/octet-stream");put("relative_path","Download/PhoneBridge-fixtures/");put("is_pending",1)}))
                    src.add(u);resolver.openOutputStream(u)!!.use{it.write(data(i))}
                    check(resolver.update(u,ContentValues().apply{put("is_pending",0)},null,null)==1)
                }
                // Exercise Android's multiple-share entry point, including Share's real forwarding activity.
                val offer=Intent(Intent.ACTION_SEND_MULTIPLE).setClassName(app.packageName,app.packageName+".ShareLauncher")
                    .setType("application/octet-stream").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                offer.clipData=ClipData.newRawUri("Batch fixture",src.first()).apply{src.drop(1).forEach{addItem(ClipData.Item(it))}}
                offer.putParcelableArrayListExtra(Intent.EXTRA_STREAM,ArrayList(src))
                app.startActivity(offer)
                withTimeout(120_000){app.sharing.ui.first{!it.preparing && it.files.size==count && it.files.first().name==name(0)}}
                if(tap) {
                    val size=android.text.format.Formatter.formatShortFileSize(app,names.values.sumOf { data(it).size.toLong() })
                    withTimeout(20_000) {
                        var button=ins.shareNode("Send ($count)  ·  $size")
                        while(button==null){delay(100);button=ins.shareNode("Send ($count)  ·  $size")}
                        check(generateSequence(button){it.parent}.first{it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                        while(ins.shareNode("Choose a receiver")==null)delay(100)
                    }
                    Log.i("PBBatchTest","NFC sender ready $tag")
                } else withTimeout(65_000){while(!withContext(Dispatchers.Main){app.sharing.bluetoothReachable(peer.key)})delay(200)}
                withContext(Dispatchers.Main){
                    if(queued){
                        val due=System.currentTimeMillis()+6500
                        if(overnight){
                            val local=java.time.LocalTime.now();val minute=local.hour*60+local.minute
                            val testPolicy=p.transferPolicy.copy(overnightStart=(minute+1439)%1440,overnightEnd=(minute+8)%1440)
                            app.settings.edit{it.copy(transferPolicy=testPolicy)}
                            app.prefs.first{it.transferPolicy==testPolicy}
                            ui.moveTaskToBack(true)
                            withTimeout(6000){while(ui.resumed)delay(50)}
                        }
                        queuedId=app.transferQueue.enqueue(QueueTarget(QueueDestination.PHONE,peer.key,peer.name),
                            QueuePriority.HIGH,if(overnight)QueueTiming.OVERNIGHT else QueueTiming.AT,due,emptyList(),app.sharing.selectedForQueue())
                        app.sharing.clear()
                        if(!overnight){
                            delay(1200)
                            check(app.transferQueue.rows.value.any{it.id==queuedId && !it.started})
                        }
                    }else if(!tap)app.sharing.sendSaved(peer)
                }
            }else{
                withTimeout(40_000){
                    while(true){
                        if(ins.shareNode("Ready to receive")!=null)break
                        val button=ins.shareNode("Receive files")
                        if(button!=null){
                            val target=generateSequence(button){it.parent}.firstOrNull{it.isClickable}
                            if(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true)break
                        }
                        delay(150)
                    }
                    while(ins.shareNode("Ready to receive")==null)delay(100)
                }
                check(output().isEmpty());Log.i("PBBatchTest","Ready $tag")
            }
            val stop=app.cacheDir.resolve("$tag.stop")
            val result=try{withTimeout(330_000){while(true){
                check(!stop.exists()){"The other fixture stopped"}
                val current=app.sharing.transfers.current.value
                if(current!=null && current.finishedAt!=0L && current.files.firstOrNull()?.name==name(0))return@withTimeout current
                delay(120)
            };error("unreachable")}}finally{stop.delete()}
            check(result.stage==TransferStage.COMPLETE){result.message};check(result.files.size==count && result.reusedBytes==0L)
            check(result.bytes==names.values.sumOf{data(it).size.toLong()})
            val stats=requireNotNull(result.diagnostics)
            check(stats.payloadBytes==result.bytes)
            if(!slow)check(stats.retransmissions!=null && stats.rttUs!=null && stats.frequencyMhz!=null)
            val received=if(tx) emptyMap() else output().also{check(it.keys==names.keys){"Expected $count verified files, found "+it.size}}
            val fingerprint=MessageDigest.getInstance("SHA-256")
            repeat(count){i->
                val read=resolver.openInputStream(if(tx)src[i] else received.getValue(name(i)))!!.use{it.readBytes()}
                check(read.contentEquals(data(i)) && result.files[i].hash==hash(read));fingerprint.update(read)
            }
            if(queued && tx)withTimeout(10_000){app.transferQueue.rows.first{rows->rows.none{it.id==queuedId}}}
            val status=app.sharing.ui.value;check(status.method==when {tap->"NFC";slow->"Bluetooth";else->"Wi-Fi Direct"})
            // Capturing the current app window is optional. Some Android builds do not
            // expose a foreground accessibility window during a sharesheet test.
            if(ins.shareNode("Transfer complete")!=null)runCatching {
                val bitmap=ins.uiAutomation.takeScreenshot()
                if(bitmap!=null){try{app.cacheDir.resolve("pb-batch-ui.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}}finally{bitmap.recycle()}}
            }
            ins.sendStatus(0,Bundle().apply {putString("batchResult","files=$count bytes="+result.bytes+" sha256="+fingerprint.digest().hexShare()+" method="+status.method+" role="+status.role)})
        }}finally{runBlocking {
            withContext(Dispatchers.Main){if(queuedId.isNotEmpty())app.transferQueue.remove(queuedId);if(app.sharing.ui.value.busy)app.sharing.cancel()}
            app.settings.edit{it.copy(maxFiles=p.maxFiles,phoneFileTransport=p.phoneFileTransport,internetFileHandoff=p.internetFileHandoff,transferPolicy=if(overnight && tx)p.transferPolicy else it.transferPolicy)}
            src.forEach{resolver.delete(it,null,null)}
            if(!tx)output().forEach{(n,u)->if(resolver.openInputStream(u)?.use{it.readBytes().contentEquals(data(names.getValue(n)))}==true)resolver.delete(u,null,null)}
        };ins.runOnMainSync{if(!ui.isFinishing)ui.finish()}}
    }
}
