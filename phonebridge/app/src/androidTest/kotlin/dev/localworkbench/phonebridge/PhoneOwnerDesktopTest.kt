package dev.localworkbench.phonebridge

import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Physical alternate-role probe. The host reads only a short-lived grant in this test's private directory. */
class PhoneOwnerDesktopTest {
    @Test fun receiveThenSendAsGroupOwner(){
        val ins=InstrumentationRegistry.getInstrumentation();val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("phoneOwnerId"));val id=UUID.fromString(args.getString("phoneOwnerId")).toString()
        val app=ins.targetContext.applicationContext as Bridge;val p=runBlocking{app.loadedPrefs()}
        check(p.peer!=null && !p.verifySending && !p.verifyReceiving && !p.fileRoutes.containsKey("pbowner") && !app.sharing.ui.value.busy && !app.personalCallInProgress)
        val name="PB-owner-$id.pbowner";val bytes=("Physical S26 owner test "+id).toByteArray();val hash=MessageDigest.getInstance("SHA-256").digest(bytes).hexShare()
        val meta=FileMeta(name,bytes.size.toLong(),"application/octet-stream",hash);val dir=app.cacheDir.resolve("PB-owner-$id");check(dir.mkdir())
        val grant=ShareKeys.grant(ShareKeys.randomBytes(32)).copy(version=3);val back=grant.copy(id=UUID.randomUUID().toString(),token=b64(ShareKeys.randomBytes(32)),version=1)
        val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);val cr=app.contentResolver
        fun received():Uri?=cr.query(coll,arrayOf("_id"),"_display_name=? AND owner_package_name=? AND relative_path=? AND is_pending=0",arrayOf(name,app.packageName,"Download/"),null)!!.use { if(it.moveToFirst())ContentUris.withAppendedId(coll,it.getLong(0)) else null }
        check(received()==null);val radio=ShareRadio(app)
        try{runBlocking {
            withContext(Dispatchers.Main){app.link.wifi.yieldToFiles()}
            val route=radio.open(grant,true,args.getString("ownerMHz")?.toIntOrNull() ?: 0);check(route.owner && route.host==route.local)
            dir.resolve("frequency").writeText(route.mhz.toString())
            dir.resolve("temp").writeText(wire.encodeToString(listOf(grant,back)));check(dir.resolve("temp").renameTo(dir.resolve("ready")))
            val allow={ !app.prefs.value.verifyReceiving && !app.personalCallInProgress }
            ShareStream.receive(app,route,grant,{},{},allow,upload=listOf(meta),peerKey="synthetic/"+id,interrupt={})
            val copy=cr.openInputStream(requireNotNull(received()))!!.use{it.readBytes()};check(copy.contentEquals(bytes));check(!app.prefs.value.verifySending)
            val source=dir.resolve("returned");source.writeBytes(copy);ShareStream.send(route,back,listOf(ShareSource(meta,source)),{},{},interrupt={})
        }}finally{runBlocking{radio.close(grant);withContext(Dispatchers.Main){app.link.wifi.filesFinished()}};received()?.let{cr.delete(it,null,null)};dir.deleteRecursively()}
    }
}
