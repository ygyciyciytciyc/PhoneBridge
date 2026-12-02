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

@RunWith(AndroidJUnit4::class) class DirectResumeTest {
    @Test fun interruptedResumeAndSkipOverWifiDirect(){
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        val role=args.getString("fixtureRole").orEmpty();assumeTrue(role in setOf("send","receive"))
        val owner=role=="send";val id=UUID.fromString(args.getString("fixtureId")).toString()
        val app=ins.targetContext.applicationContext as SharingApplication;val p=runBlocking{app.loadedPrefs()}
        val peer=p.shareContacts.single{digest(it.key.toByteArray())==args.getString("fixturePeer")}
        val key=ShareKeys.pair(peer.key);val g=ShareKeys.grant(key,id,args.getString("fixturePin")!!)
        val name="PB-resume-$id.bin";val file=app.cacheDir.resolve(name);val buf=ByteArray(131072);val rng=java.util.Random(id.hashCode().toLong())
        val h=MessageDigest.getInstance("SHA-256");val bytes=16L*1024*1024
        if(owner)file.outputStream().use{out->repeat(128){rng.nextBytes(buf);h.update(buf);out.write(buf)}}
        val meta=FileMeta(name,bytes,"application/octet-stream",h.digest().hexShare())
        val a=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        val r=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try{runBlocking{
            check(!p.verifySending && !p.verifyReceiving && p.skipIdenticalFiles && !app.personalCallInProgress)
            withContext(Dispatchers.Main){withTimeout(10_000){while(!a.resumed)delay(100)}
                app.sharing.personalGroup(g,owner){route->
                    check(route.owner==owner && route.iface.startsWith("p2p"));var sha="";var cut=0L
                    for(round in 0..2){
                        val roundId=UUID.nameUUIDFromBytes(("$id/$round").toByteArray()).toString()
                        val grant=g.copy(id=roundId,token=ShareKeys.grant(key,roundId,g.pin).token)
                        var socket:Closeable?=null;var sent=0L;var offset=0L;var skipped=false
                        val reuse:(List<FileCursor>)->Unit={v->offset=v.single().offset;skipped=v.single().skip}
                        val progress:(Long)->Unit={n->sent=n;if(!owner && round==0 && n>=524288){cut=n;socket?.close();throw java.io.EOFException("Intentional interruption")}}
                        if(!owner && round>0)delay(850)
                        val result=runCatching{
                            if(owner)ShareStream.send(route,grant,listOf(ShareSource(meta,file)),{},progress,reuse){socket=it}
                            else sha=ShareStream.receive(app,route,grant,{},progress,{true},reuse){socket=it}.single().hash
                        }
                        if(round==0){check(result.isFailure && sent>0);if(!owner)check(cut>0)}
                        else {result.getOrThrow();if(round==1){check(offset in 1 until bytes && sent==bytes-offset && !skipped);if(!owner)check(offset==cut)}
                            else check(skipped && offset==bytes && sent==0L)}
                        Log.i("PBResumeQA","round=$round role=$role interface="+route.iface+" offset=$offset payload=$sent skip=$skipped")
                    }
                    if(!owner)withContext(Dispatchers.IO){
                        val u=r.query(coll,arrayOf("_id"),"_display_name=? AND relative_path=?",arrayOf(name,"Download/"),null)!!.use{check(it.moveToFirst());ContentUris.withAppendedId(coll,it.getLong(0))}
                        val check=MessageDigest.getInstance("SHA-256");r.openInputStream(u)!!.use{input->while(true){val n=input.read(buf);if(n<0)break;check.update(buf,0,n)}}
                        check(check.digest().hexShare()==sha);r.delete(u,null,null)
                    }
                }
            }
        }}finally{if(owner)file.delete();ins.runOnMainSync{if(!a.isFinishing)a.finish()}}
    }
}
