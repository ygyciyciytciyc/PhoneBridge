package dev.localworkbench.phonebridge

import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.UUID

/** Receives a host-generated batch, reopens every file, then sends it back through the saved desktop link. */
class DesktopBatchTest {
    @Test fun roundTripOnPairedGroup(){
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("desktopBatchId"));val tag="PB-pc-"+UUID.fromString(args.getString("desktopBatchId"))
        val count=args.getString("desktopBatchCount")!!.toInt();require(count in 1..SHARE_MAX_FILES)
        val queued=args.getString("desktopQueued")=="yes";val overnight=args.getString("desktopOvernight")=="yes";var queueId=""
        val app=ins.targetContext.applicationContext as Bridge;val p=runBlocking{app.loadedPrefs()}
        check(p.enabled && p.peer!=null && !p.verifySending && !p.verifyReceiving && !app.personalCallInProgress && !app.sharing.ui.value.busy)
        check(!p.fileRoutes.containsKey("pbbatch"));val resolver=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val expected=(0 until count).associateBy{"$tag-$it.pbbatch"};fun data(i:Int)=(tag+"/"+i).toByteArray()
        fun received():Map<String,Uri> = buildMap {resolver.query(coll,arrayOf("_id","_display_name"),"_display_name GLOB ? AND relative_path=? AND owner_package_name=? AND is_pending=0",arrayOf("$tag-*.pbbatch","Download/",app.packageName),null)!!.use { c->
            while(c.moveToNext()){val name=c.getString(1);if(name in expected)put(name,ContentUris.withAppendedId(coll,c.getLong(0)))}
        }}
        check(received().isEmpty());val marker=app.cacheDir.resolve("$tag.confirmed");val stop=app.cacheDir.resolve("$tag.stop")
        val screen=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try{runBlocking {
            val monitor=launch {while(isActive){check(!stop.isFile){"Desktop fixture stopped"};delay(250)}}
            try{
            app.settings.edit {it.copy(maxFiles=maxOf(count,p.fileLimit))}
            withContext(Dispatchers.Main){app.link.start(p.active);if(!app.link.authenticated)app.link.wifi.requestSavedDesktop(p.active)}
            withTimeout(150_000){app.link.ui.first{it.authenticated};while((app.link.desktop?.maxFiles ?: 0)<count)delay(100)}
            val route=requireNotNull(app.link.wifi.route)
            check(route.iface.isNotEmpty() && (if(route.owner)route.host.hostAddress==DirectWifi.DESKTOP_STATION && route.local.hostAddress==DirectWifi.PHONE_OWNER
                else route.host.hostAddress==DirectWifi.HOST))
            Log.i("PBBatchTest","Ready $tag")
            val rx=withTimeout(330_000){app.sharing.transfers.current.filterNotNull().first{!it.sending && it.finishedAt!=0L && it.files.firstOrNull()?.name in expected}}
            check(rx.stage==TransferStage.COMPLETE){rx.message};check(rx.files.size==count && rx.reusedBytes==0L)
            val files=received();check(files.keys==expected.keys);val digest=MessageDigest.getInstance("SHA-256")
            val uris=expected.map{(name,i)->val u=files.getValue(name);val bytes=resolver.openInputStream(u)!!.use{it.readBytes()};check(bytes.contentEquals(data(i)));digest.update(bytes);u}
            Log.i("PBBatchTest","Received $tag sha256="+digest.digest().hexShare())
            withTimeout(60_000){while(!marker.isFile || app.sharing.ui.value.busy)delay(100)}
            withContext(Dispatchers.Main){app.sharing.select(uris)}
            withTimeout(120_000){app.sharing.ui.first{!it.preparing && it.files.size==count}}
            withContext(Dispatchers.Main){
                val pc=requireNotNull(p.peer)
                if(queued){
                    if(overnight){
                        val local=java.time.LocalTime.now();val minute=local.hour*60+local.minute
                        val testPolicy=p.transferPolicy.copy(overnightStart=(minute+1439)%1440,overnightEnd=(minute+8)%1440)
                        app.settings.edit{it.copy(transferPolicy=testPolicy)}
                        app.prefs.first{it.transferPolicy==testPolicy}
                        screen.moveTaskToBack(true)
                        withTimeout(6000){while((screen as ShareExperienceActivity).resumed)delay(50)}
                    }
                    queueId=app.transferQueue.enqueue(QueueTarget(QueueDestination.DESKTOP,pc.id,pc.name,pc.id,pc.pin),
                        QueuePriority.NORMAL,if(overnight)QueueTiming.OVERNIGHT else QueueTiming.AT,System.currentTimeMillis()+5000,
                        emptyList(),app.sharing.selectedForQueue())
                    app.sharing.clear()
                }else app.sharing.sendToDesktop(pc)
            }
            val tx=withTimeout(330_000){app.sharing.transfers.current.filterNotNull().first{it.sending && it.finishedAt!=0L && it.files.firstOrNull()?.name in expected}}
            if(queued)withTimeout(10_000){app.transferQueue.rows.first{rows->rows.none{it.id==queueId}}}
            check(tx.stage==TransferStage.COMPLETE){tx.message};check(tx.files.size==count && tx.bytes==rx.bytes)
            check(app.link.authenticated && app.link.wifi.route==route);Log.i("PBBatchTest","Sent $tag on "+route.iface)
            }finally{monitor.cancel()}
        }}finally{marker.delete();stop.delete();runBlocking{if(queueId.isNotEmpty())withContext(Dispatchers.Main){app.transferQueue.remove(queueId)};app.settings.edit{it.copy(maxFiles=p.maxFiles,transferPolicy=if(overnight)p.transferPolicy else it.transferPolicy)}};ins.runOnMainSync{screen.finish()}
            received().forEach{(n,u)->if(resolver.openInputStream(u)!!.use{it.readBytes().contentEquals(data(expected.getValue(n)))})resolver.delete(u,null,null)}
        }
    }
}
