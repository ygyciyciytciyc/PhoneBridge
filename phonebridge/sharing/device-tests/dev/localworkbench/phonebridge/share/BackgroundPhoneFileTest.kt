package dev.localworkbench.phonebridge.share

import android.app.NotificationManager
import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Coordinated only by an explicit fixture argument. It uses a generated file and a phone both users already saved. */
@RunWith(AndroidJUnit4::class) class BackgroundPhoneFileTest {
    @Test fun identifySavedPeerForHardwareTest(){
        assumeTrue(InstrumentationRegistry.getArguments().getString("bgIdentity")=="yes")
        InstrumentationRegistry.getInstrumentation().sendStatus(0,android.os.Bundle().apply{putString("fixturePublicDigest",digest(ShareKeys.publicKey.toByteArray()));putString("fixtureTlsPin",ShareKeys.tls.second)})
    }
    @Test fun savedPhonesTransferOutsideShare() {
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        val role=args.getString("bgRole").orEmpty();assumeTrue(role in listOf("send","receive"))
        val tag=args.getString("bgTag").orEmpty();require(tag.matches(Regex("PBbg[A-Za-z0-9]{4,24}")))
        val peerId=args.getString("bgPeer").orEmpty();require(peerId.matches(Regex("[A-Za-z0-9_-]{43}")))
        val requireBio=args.getString("bgBiometric")=="user"
        val direct=args.getString("bgRadio")=="direct"
        val expectedMethod=if(direct)"Wi-Fi Direct" else "Bluetooth"
        val app=ins.targetContext.applicationContext as SharingApplication
        val nm=app.getSystemService(NotificationManager::class.java);val net=app.getSystemService(ConnectivityManager::class.java)
        val p=runBlocking {app.loadedPrefs()};val peer=p.shareContacts.single { digest(it.key.toByteArray())==peerId }
        val name="$tag.bin";val data=ByteArray(416*1024+57){((it*79+tag.last().code) and 255).toByte()}
        val size=args.getString("bgBytes")?.toLong() ?: data.size.toLong()
        require(size in 1..10_000_000_000L);val large=size!=data.size.toLong()
        var sha=if(large)"" else MessageDigest.getInstance("SHA-256").digest(data).hexShare()
        fun fileHash(u:android.net.Uri):String=app.contentResolver.openInputStream(u)!!.use { input->
            val md=MessageDigest.getInstance("SHA-256");val buf=ByteArray(1024*1024)
            while(true){val n=input.read(buf);if(n<0)break;md.update(buf,0,n)};md.digest().hexShare()
        }
        val wifi={net.allNetworks.filter{net.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)==true}
            .mapNotNull{net.getLinkProperties(it)?.interfaceName?.takeIf{n->n.startsWith("wlan")}?.let{n->it.networkHandle to n}}.toSet()}
        val path=Environment.DIRECTORY_DOWNLOADS+"/"
        fun lookup()=app.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,arrayOf("_id"),"_display_name=? AND relative_path=?",arrayOf(name,path),null)?.use {
            if(it.moveToFirst())android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI,it.getLong(0)) else null
        }
        check(lookup()==null){"Choose a fresh synthetic filename"}
        fun verifyMetrics(record:TransferDetails) {
            val stats=requireNotNull(record.diagnostics)
            assertEquals(size,stats.payloadBytes)
            check((stats.sustainedBps ?: 0)>0 && (stats.hashBps ?: 0)>0)
            check((if(record.sending)stats.readBps else stats.writeBps)?.let{it>0}==true)
            if(direct)check(stats.frequencyMhz!=null && stats.retransmissions!=null && stats.rttUs!=null && stats.jitterUs!=null)
            else check(stats.transport=="Bluetooth L2CAP" && stats.retransmissions==null)
            check(stats.batteryC!=null)
        }
        var source:android.net.Uri?=null
        val activity=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        val marker="PhoneBridgeBGTest"
        try {runBlocking {
            withTimeout(12_000){while(!activity.resumed || !activity.hasWindowFocus())delay(150)}
            withContext(Dispatchers.Main){activity.requestFileAccess(role=="receive")}
            withTimeout(60_000){while(!app.sharing.fileAccess || (role=="receive" && !nm.areNotificationsEnabled()))delay(150)}
            check(!app.personalCallInProgress && !app.sharing.ui.value.busy)
            if(role=="receive"){
                app.settings.edit {it.copy(backgroundFiles=true,phoneFileTransport=if(direct)PhoneFileTransport.DIRECT else PhoneFileTransport.BACKGROUND,verifyBackgroundFiles=it.verifyBackgroundFiles || requireBio)}
                if(!requireBio)check(!p.verifyReceiving && !p.verifyBackgroundFiles)
                withTimeout(12_000){while(nm.activeNotifications.none {it.id==113})delay(200)}
                check(ins.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                withTimeout(6500){while(activity.resumed)delay(100)}
                val before=wifi();val original=net.activeNetwork
                android.util.Log.i(marker,"READY receiver background; infrastructure WLAN count="+before.size)
                withTimeout(if(large)3_600_000L else 150_000L){
                    val d=app.sharing.transfers.current.filterNotNull().first{it.files.any{f->f.name==name}}
                    check(!activity.resumed)
                    var sawProgress=false;var sawVerification=false;var sawLive=false;var reported=0L
                    while(true){
                        val notes=nm.activeNotifications
                        if(notes.any{it.id==115 && it.isOngoing})sawLive=true
                        if(notes.any{it.id==108 && it.notification.channelId=="saved-phone-approval"})sawVerification=true
                        val live=app.sharing.transfers.current.value
                        if(large && live!=null && live.bytes-reported>=500_000_000L){reported=live.bytes;android.util.Log.i(marker,"Receiving "+live.bytes+"/"+size+" at "+live.bitsPerSecond+" bit/s")}
                        check(!activity.resumed){"Receiving opened the main Share screen"}
                        if(live?.id==d.id && live.stage==TransferStage.TRANSFERRING && live.bytes>0)sawProgress=true
                        if(live?.id==d.id && live.finishedAt!=0L){
                            check(live.stage==TransferStage.COMPLETE){live.message};check(live.bytes==size && live.reusedBytes==0L);verifyMetrics(live);break
                        }
                        delay(75)
                    }
                    check(sawLive && (sawProgress || direct));if(requireBio)check(sawVerification)
                    check(app.sharing.ui.value.method==expectedMethod)
                    withTimeout(4000){while(nm.activeNotifications.none {it.id==115 && !it.isOngoing})delay(90)}
                }
                if(!direct)check(before==wifi() && original==net.activeNetwork){"Default or infrastructure WLAN changed"}
                val received=requireNotNull(lookup());val digest=fileHash(received);if(!large)assertEquals(sha,digest);sha=digest
                android.util.Log.i(marker,"PASS receiver bytes="+size+" role="+app.sharing.ui.value.role+" payloadBps="+app.sharing.transfers.current.value!!.bitsPerSecond+" SHA256 "+sha+" WLAN count="+before.size+" biometric="+requireBio+" transport="+expectedMethod)
            } else {
                check(!p.verifySending);app.settings.edit {it.copy(phoneFileTransport=PhoneFileTransport.DIRECT)}
                val before=wifi();val original=net.activeNetwork
                source=app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
                    put("_display_name",name);put("mime_type","application/octet-stream");put("relative_path",Environment.DIRECTORY_DOWNLOADS+"/PhoneBridge-fixtures/");put("is_pending",1)})
                app.contentResolver.openOutputStream(requireNotNull(source))!!.use{out->
                    if(!large)out.write(data) else {
                        val md=MessageDigest.getInstance("SHA-256");val rng=java.util.Random(tag.hashCode().toLong())
                        // An actual on-device file. Every byte is written to storage and crosses the wireless link.
                        val buf=ByteArray(1024*1024);var left=size
                        while(left>0){rng.nextBytes(buf);val n=minOf(left,buf.size.toLong()).toInt();out.write(buf,0,n);md.update(buf,0,n);left-=n}
                        sha=md.digest().hexShare();android.util.Log.i(marker,"Generated actual on-device fixture bytes="+size)
                    }
                }
                app.contentResolver.update(source!!,ContentValues().apply{put("is_pending",0)},null,null)
                withContext(Dispatchers.Main){app.sharing.select(listOf(source!!))}
                withTimeout(if(large)600_000L else 12_000L){app.sharing.ui.first{it.files.any{f->f.name==name}}}
                if(large)android.util.Log.i(marker,"Staged and hashed "+size+" bytes on sender")
                withTimeout(45_000){while(!withContext(Dispatchers.Main){app.sharing.bluetoothReachable(peer.key)})delay(200)}
                withContext(Dispatchers.Main){app.sharing.sendSaved(peer)}
                val end=withTimeout(if(large)3_000_000L else 145_000L){app.sharing.transfers.current.filterNotNull().first{it.files.any{f->f.name==name} && it.finishedAt!=0L}}
                check(end.stage==TransferStage.COMPLETE){end.message};check(end.bytes==size && end.reusedBytes==0L);assertEquals(sha,end.files.single().hash);verifyMetrics(end)
                check(app.sharing.ui.value.method==expectedMethod)
                if(!direct)check(before==wifi() && original==net.activeNetwork){"Default or infrastructure WLAN changed"}
                android.util.Log.i(marker,"PASS sender bytes="+size+" role="+app.sharing.ui.value.role+" payloadBps="+end.bitsPerSecond+" SHA256 "+sha+" WLAN count="+before.size)
            }
        }}finally{runBlocking{
            withContext(Dispatchers.Main){if(app.sharing.ui.value.busy)app.sharing.cancel()}
            app.settings.edit {it.copy(backgroundFiles=p.backgroundFiles,verifyBackgroundFiles=p.verifyBackgroundFiles,phoneFileTransport=p.phoneFileTransport)}
            // Instrumentation kills this process after the test returns. Flush the pending Android preference write.
            withContext(Dispatchers.IO) { check(app.getSharedPreferences("file-transfer-history",0).edit().commit()) }
            source?.let{app.contentResolver.delete(it,null,null)}
            lookup()?.let{u->val same=sha.isNotEmpty() && fileHash(u)==sha
                if(same)app.contentResolver.delete(u,null,null)}
        };ins.runOnMainSync{if(!activity.isFinishing)activity.finish()}}
    }
}
