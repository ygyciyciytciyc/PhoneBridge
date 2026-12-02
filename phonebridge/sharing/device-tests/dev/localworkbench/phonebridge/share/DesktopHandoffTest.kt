package dev.localworkbench.phonebridge.share

import android.content.ContentUris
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
import java.io.EOFException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** The local pinned socket can be forwarded over USB for interop checks when a desktop P2P group is unavailable.
 * The encrypted continuation always uses the physical unmetered WLAN and may not use cellular, even for ICE. */
@RunWith(AndroidJUnit4::class) class DesktopHandoffTest {
    @Test fun physicalInterop(){
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        val role=args.getString("desktopFileRole").orEmpty();assumeTrue(role in setOf("send","receive"))
        val id=UUID.fromString(args.getString("desktopFileId")).toString()
        val app=ins.targetContext.applicationContext as SharingApplication;val p=runBlocking{app.loadedPrefs()}
        val tx=role=="send";val key=MessageDigest.getInstance("SHA-256").digest(("usb-file-check/"+id).toByteArray())
        val grant=ShareKeys.grant(key,id).copy(version=3)
        val loc=InetAddress.getByName("127.0.0.1");val route=ShareRoute(true,"lo",loc,loc)
        val seed=MessageDigest.getInstance("SHA-256").digest(id.toByteArray());val data=ByteArray(65536){seed[it%seed.size]}
        val name="PB-desktop-$id.bin";val file=app.cacheDir.resolve(name)
        val sha=MessageDigest.getInstance("SHA-256").digest(data).hexShare();val meta=FileMeta(name,data.size.toLong(),"application/octet-stream",sha)
        val ref=AtomicReference<Closeable>();fun wifi()=app.fileNetworks.path()?.let{it.mode==LocationNetwork.WIFI && !it.metered}==true
        check(!app.personalCallInProgress && !p.verifySending && !p.verifyReceiving && p.internetFileHandoff && wifi()){"An idle phone on unmetered Wi-Fi is required"}
        var legs=0;var amount=0L
        val h=FileHandoff(app,grant,tx,"USB-authenticated desktop fixture",route,::wifi,{},{runCatching{ref.get()?.close()}},LocationNetwork.WIFI)
        try{runBlocking{withTimeout(125_000){
            val plan:(List<FileCursor>)->Unit={v->legs++;check(v.single().offset==if(legs==1)0L else 32768L)}
            val progress:(Long)->Unit={n->amount=n;if(!tx && legs==1 && n==32768L){ref.get()?.close();throw EOFException("Test nearby leg ended")}}
            if(tx){file.writeBytes(data);ShareStream.send(route,grant,listOf(ShareSource(meta,file)),{},progress,plan,h){ref.set(it)}}
            else {
                val result=ShareStream.receive(app,route,grant,{},progress,::wifi,plan,h,listOf(meta),"local-qa"){ref.set(it)}
                check(result.single()==meta)
                val cr=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri=cr.query(coll,arrayOf("_id"),"_display_name=?",arrayOf(name),null)!!.use{check(it.moveToFirst());ContentUris.withAppendedId(coll,it.getLong(0))}
                check(cr.openInputStream(uri)!!.use{it.readBytes()}.contentEquals(data));cr.delete(uri,null,null)
            }
            check(legs==2 && amount==32768L)
            Log.i("PBDesktopFileQA","Verified role=$role local=32768 online=32768 sha256=$sha")
        }}}finally{h.close();runCatching{ref.get()?.close()};if(tx)file.delete()}
    }
}
