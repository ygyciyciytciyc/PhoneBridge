package dev.localworkbench.phonebridge.share

import android.content.ContentUris
import android.content.Intent
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Manually switch radios only after READY; the file payload remaining is hard-capped at 32 KiB. */
@RunWith(AndroidJUnit4::class) class InternetHandoffTest {
    @Test fun smallTransfer() {
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        val role=args.getString("fixtureRole").orEmpty();assumeTrue(role in setOf("send","receive"))
        val cellular=args.getString("cellular")=="yes";val tx=role=="send"
        val id=UUID.fromString(args.getString("fixtureId")).toString()
        val app=ins.targetContext.applicationContext as SharingApplication;val p=runBlocking{app.loadedPrefs()}
        val peer=p.shareContacts.single{digest(it.key.toByteArray())==args.getString("fixturePeer")}
        val g=ShareKeys.grant(ShareKeys.pair(peer.key),id,args.getString("fixturePin")!!).copy(version=3,bands=args.getString("bands","0").toInt() and ShareRadio.capabilities(app))
        val name="PB-handoff-$id.bin";val file=app.cacheDir.resolve(name);val bytes=ByteArray(65536).also{java.util.Random(id.hashCode().toLong()).nextBytes(it)}
        val sha=MessageDigest.getInstance("SHA-256").digest(bytes).hexShare()
        val meta=FileMeta(name,65536,"application/octet-stream",sha)
        val a=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        val cr=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try{runBlocking{
            check(!p.verifySending && !p.verifyReceiving && p.internetFileHandoff && p.mobileFiles==MobileFiles.ASK && !app.personalCallInProgress)
            check(app.fileNetworks.path()?.let{it.mode==LocationNetwork.WIFI && !it.metered}==true){"Both phones must start on unmetered WLAN"}
            if(tx)file.writeBytes(bytes)
            withContext(Dispatchers.Main){withTimeout(225_000){while(!a.resumed)delay(100)
                app.sharing.personalGroup(g,tx){route->
                    check(route.owner==tx && route.iface.startsWith("p2p"));val conn=AtomicReference<Closeable>();val release=CountDownLatch(1)
                    var leg=0;var offset=0L;var amount=0L
                    val h=FileHandoff(app,g,tx,"PhoneBridge test phone",route,{true},{m->Log.i("PBHandoffQA","route=$m")},{runCatching{conn.get()?.close()};release.countDown()})
                    try {
                        val plan:(List<FileCursor>)->Unit={v->leg++;offset=v.single().offset;check(offset==if(leg==1)0L else 32768L){"Unexpected resume offset $offset"}}
                        val progress:(Long)->Unit={n->amount=n
                            if(leg==1 && n==32768L){
                                val end=android.os.SystemClock.elapsedRealtime()+18_000
                                while(!h.standbyReady && android.os.SystemClock.elapsedRealtime()<end)Thread.sleep(100)
                                check(h.standbyReady){"No internet standby channel before leaving Wi-Fi"}
                                Log.i("PBHandoffQA","READY $role localBytes=32768 frequencyMHz="+route.mhz)
                                if(tx)check(release.await(105,TimeUnit.SECONDS)){"No physical switch occurred before the test deadline"}
                                else if(!cellular){conn.get()?.close()}
                            }
                            if(leg>=2)check(n<=32768)
                        }
                        if(tx)ShareStream.send(route,g,listOf(ShareSource(meta,file)),{},progress,plan,h){conn.set(it)}
                        else check(ShareStream.receive(app,route,g,{},progress,{true},plan,h){conn.set(it)}.single()==meta)
                        check(leg==2 && offset==32768L && amount==32768L)
                        if(!tx)withContext(Dispatchers.IO){
                            val uri=cr.query(coll,arrayOf("_id"),"_display_name=?",arrayOf(name),null)!!.use{check(it.moveToFirst());ContentUris.withAppendedId(coll,it.getLong(0))}
                            check(cr.openInputStream(uri)!!.use{it.readBytes()}.contentEquals(bytes));cr.delete(uri,null,null)
                        }
                        check(app.prefs.value.mobileFiles==MobileFiles.ASK)
                        Log.i("PBHandoffQA","PASS $role local=32768 online=32768 checksum=$sha")
                    }finally{h.close();runCatching{conn.get()?.close()};release.countDown()}
                }
            }}
        }}finally{if(tx)file.delete();ins.runOnMainSync{if(!a.isFinishing)a.finish()}}
    }
}
