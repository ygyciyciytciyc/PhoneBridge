package dev.localworkbench.phonebridge.share

import android.content.ContentUris
import android.graphics.Bitmap
import android.net.Uri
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
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class) class ReliableSharingTest {
    private val ins get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=ins.targetContext.applicationContext as SharingApplication
    @Test fun interruptedAndDuplicateFilesAreVerifiedInTheirFolders(){
        val tag="PBR-"+UUID.randomUUID().toString().take(12)
        val r=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val p=runBlocking{app.loadedPrefs()}
        val fixtureRule="pbrtest";val previous=p.fileRoutes[fixtureRule]
        fun row(name:String):Pair<Uri,String>?=r.query(coll,arrayOf("_id","relative_path"),"_display_name=? AND is_pending=0",arrayOf(name),null)?.use {
            if(it.moveToFirst())ContentUris.withAppendedId(coll,it.getLong(0)) to it.getString(1) else null
        }
        fun hash(data:ByteArray)=MessageDigest.getInstance("SHA-256").digest(data).hexShare()
        val random=java.util.Random(tag.hashCode().toLong());val payload=ByteArray(192_019).also(random::nextBytes)
        val png=ByteArrayOutputStream().use{out->Bitmap.createBitmap(2,2,Bitmap.Config.ARGB_8888).apply{eraseColor(tag.hashCode() or -0x1000000)}.compress(Bitmap.CompressFormat.PNG,100,out);out.toByteArray()}
        val names=listOf("$tag.txt","$tag.png","$tag.bin","$tag.$fixtureRule","$tag-copy.txt")
        val pieces=listOf(payload,png,tag.toByteArray(),(tag+"extra").toByteArray(),payload)
        val fs=pieces.mapIndexed{i,b->FileMeta(names[i],b.size.toLong(),if(i==1)"image/png" else "application/octet-stream",hash(b))}
        val peer="test-key-"+tag
        try{
            runBlocking{app.settings.edit{it.copy(fileRoutes=it.fileRoutes+(fixtureRule to "Documents"),skipIdenticalFiles=true)};app.prefs.first{it.fileRoutes[fixtureRule]=="Documents" && it.skipIdenticalFiles}}
            ShareDownloads(app,fs,peer).use{d->val first=d.prepare();check(first.first().offset==0L);d.write(payload,65537)}
            val ledger=app.getSharedPreferences("received-files-v2",0)
            val u=Uri.parse(ledger.all.entries.single{it.key.startsWith("partial/"+digest(peer.toByteArray()))}.value as String)
            r.query(u,arrayOf("relative_path","is_pending"),null,null,null)!!.use{check(it.moveToFirst());assertEquals("Download/PhoneBridge/",it.getString(0));assertEquals(1,it.getInt(1))}
            assertNull(row(names.first()))
            ShareDownloads(app,fs,peer).use{d->
                val plan=d.prepare();assertEquals(65537L,plan.first().offset);assertTrue(plan.last().skip)
                fs.forEachIndexed{i,f->if(!plan[i].skip)d.write(pieces[i].copyOfRange(plan[i].offset.toInt(),pieces[i].size));d.finish(f.hash)};d.commit()
            }
            listOf("Documents/","DCIM/","Download/","Documents/").forEachIndexed{i,path->
                val entry=requireNotNull(row(names[i])){names[i]+" missing"};assertEquals(path,entry.second);assertArrayEquals(pieces[i],r.openInputStream(entry.first)!!.use{it.readBytes()})}
            assertNull(row(names.last()))
            ShareDownloads(app,fs,peer).use{d->val plan=d.prepare();assertTrue(plan.all{it.skip});fs.forEach{d.finish(it.hash)};d.commit()}
            val changed=row(names.first())!!.first;r.openOutputStream(changed,"wt")!!.use{it.write(ByteArray(payload.size){1})}
            ShareDownloads(app,listOf(fs.first()),peer).use{d->assertEquals(FileCursor(),d.prepare().single())}
            android.util.Log.i("PhoneBridgeStorageQA","PASS partial persisted 65537 bytes; skip verified by content; same-size edit detected; DCIM, Documents, Downloads and custom rule verified")
        }finally{
            names.forEach{row(it)?.let{(u,_)->r.delete(u,null,null)}}
            val ledger=app.getSharedPreferences("received-files-v2",0);val edit=ledger.edit()
            fs.forEach{edit.remove("received/"+it.hash+"/"+it.size)}
            ledger.all.filterKeys{it.startsWith("partial/"+digest(peer.toByteArray())+"/")}.forEach{(key,value)->runCatching{r.delete(Uri.parse(value as String),null,null)};edit.remove(key)}
            edit.commit()
            runBlocking{app.settings.edit{it.copy(skipIdenticalFiles=p.skipIdenticalFiles,fileRoutes=if(previous==null)it.fileRoutes-fixtureRule else it.fileRoutes+(fixtureRule to previous))}}
        }
    }
    @Test fun preservesNamesWithDifferentBytesAndRecognizesPriorReleases(){
        val tag="PBRcollision-"+UUID.randomUUID().toString().take(12);val name=tag+".txt"
        val r=app.contentResolver;val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        runBlocking{app.loadedPrefs()};val peer="name-test-"+tag
        fun meta(bytes:ByteArray)=FileMeta(name,bytes.size.toLong(),"text/plain",MessageDigest.getInstance("SHA-256").digest(bytes).hexShare())
        val one=(tag+"-one").toByteArray();val two=(tag+"-two").toByteArray();val legacy=(tag+"-old").toByteArray()
        val files=listOf(one,two,legacy).map(::meta)
        try{
            for((f,bytes) in files.zip(listOf(one,two)))ShareDownloads(app,listOf(f),peer).use{d->
                assertEquals(FileCursor(),d.prepare().single());d.write(bytes);d.finish(f.hash);d.commit()
            }
            val result=mutableSetOf<String>();r.query(coll,arrayOf("_id"),"relative_path=? AND _display_name LIKE ? AND is_pending=0",arrayOf("Documents/","$tag%"),null)!!.use{c->
                while(c.moveToNext())r.openInputStream(ContentUris.withAppendedId(coll,c.getLong(0)))!!.use{result+=it.readBytes().decodeToString()}}
            assertEquals(setOf(one.decodeToString(),two.decodeToString()),result)
            val u=r.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),android.content.ContentValues().apply{
                put("_display_name",tag+"-legacy.txt");put("mime_type","text/plain");put("relative_path","Download/PhoneBridge/");put("is_pending",1)})!!
            r.openOutputStream(u,"w")!!.use{it.write(legacy)};r.update(u,android.content.ContentValues().apply{put("is_pending",0)},null,null)
            val f=files.last();ShareDownloads(app,listOf(f),peer).use{d->assertEquals(FileCursor(f.size,true),d.prepare().single());d.finish(f.hash);d.commit()}
        }finally{
            val rows=mutableListOf<Uri>();r.query(coll,arrayOf("_id"),"owner_package_name=? AND _display_name LIKE ?",arrayOf(app.packageName,"$tag%"),null)?.use{c->
                while(c.moveToNext())rows+=ContentUris.withAppendedId(coll,c.getLong(0))}
            rows.forEach{r.delete(it,null,null)}
            val ledger=app.getSharedPreferences("received-files-v2",0);ledger.edit().also{edit->files.forEach{edit.remove("received/"+it.hash+"/"+it.size)}}.commit()
        }
    }
    /** Outputs a real QR bitmap, using the target's nonexportable identity. No peer is silently saved by this fixture. */
    @Test fun exchangeQrImage(){
        val args=InstrumentationRegistry.getArguments();val op=args.getString("qrOp").orEmpty();assumeTrue(op in setOf("invite","reply","finish","verify"))
        val me=ShareContact(ShareKeys.publicKey,"QR test "+android.os.Build.MODEL)
        fun input(k:String)=QrSetup.decode(requireNotNull(args.getString(k)))
        val out=when(op){
            "invite"->QrSetup.invite(me)
            "reply"->QrSetup.reply(input("a"),me)
            "finish"->QrSetup.finish(input("a"),input("b"))
            else->{val a=input("a");val b=input("b");val c=input("c");QrSetup.verify(a,b,c)
                check(runCatching{QrSetup.verify(a,b,c.copy(challenge="wrong"))}.isFailure);null}
        }
        if(out!=null){val bitmap=QrSetup.bitmap(QrSetup.encode(out));app.cacheDir.resolve("fixture-pair-qr.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}}
        else app.cacheDir.resolve("fixture-pair-qr.png").delete()
    }
}
