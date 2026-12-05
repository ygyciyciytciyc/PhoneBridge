package dev.localworkbench.phonebridge.share

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID

/** Optional two-handset fixture. Only the test's own generated files and temporary pairing are used. */
class EnhancedFilesDeviceTest {
    private val ins get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=ins.targetContext.applicationContext as SharingApplication
    private val args get()=InstrumentationRegistry.getArguments()

    private suspend fun click(label:String) {
        withTimeout(12000){
            var n=ins.shareNode(label)
            while(n==null){delay(100);n=ins.shareNode(label)}
            check(generateSequence(n){it.parent}.first{it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
    }

    private fun capture(name:String) {
        ins.waitForIdleSync()
        check(ins.uiAutomation.rootInActiveWindow?.packageName==app.packageName)
        val shot=requireNotNull(ins.uiAutomation.takeScreenshot())
        try { app.cacheDir.resolve(name+".png").outputStream().use{shot.compress(Bitmap.CompressFormat.PNG,100,it)} }
        finally { shot.recycle() }
    }

    @Test fun streamDocumentWithoutStage()=runBlocking {
        val cr=app.contentResolver
        val uri=requireNotNull(cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
            put(MediaStore.MediaColumns.DISPLAY_NAME,"PB-stream-test-"+UUID.randomUUID()+".bin")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        val dir=app.cacheDir.resolve("pb-test-"+UUID.randomUUID())
        try {
            val data=ByteArray(350123){(it*13).toByte()}
            cr.openOutputStream(uri)!!.use{it.write(data)}
            val src=stageShares(app,listOf(uri),null,dir,direct=true).single()
            assertFalse(dir.exists());assertNull(src.file)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(data).hexShare(),src.meta.hash)
            assertArrayEquals(data.copyOfRange(123,data.size),src.open(123).use{it.readBytes()})
        } finally {cr.delete(uri,null,null);dir.deleteRecursively()}
        Unit
    }

    @Test fun sharingSettings() {
        assumeTrue(args.getString("enhancedUi")=="yes")
        val original=runBlocking{app.loadedPrefs()}
        assumeTrue("The toggle test needs an idle folder sync",original.syncTree.isEmpty())
        val a=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java)
            .putExtra(ShareExperienceActivity.OPEN_SETTINGS,true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        try {
            runBlocking{
                if(original.enhancedFiles){click("Classic");withTimeout(5000){app.settings.flow.first{!it.enhancedFiles}}}
                click("Enhanced");withTimeout(5000){app.settings.flow.first{it.enhancedFiles}}
                withTimeout(5000){
                while(ins.shareNode("Desktop IP address")==null &&
                      ins.shareNode("Pair a desktop in Devices to use local network or USB transfers.")==null)delay(100)
            }}
            ins.waitForIdleSync()
            val selected=requireNotNull(ins.shareNode("Enhanced"))
            check(generateSequence(selected){it.parent}.any{it.isChecked || it.isSelected})
            capture("enhanced-settings")
            runBlocking{click("Classic");withTimeout(5000){app.settings.flow.first{!it.enhancedFiles}}}
        } finally {
            runBlocking{app.settings.edit{it.copy(enhancedFiles=original.enhancedFiles,syncTree=original.syncTree,syncDesktop=original.syncDesktop)}}
            ins.runOnMainSync{a.finish()}
        }
    }

    /** Optional round trip through the normal Sharesheet, receiver picker and Accept control. */
    @Test fun installedDesktop()=runBlocking {
        val address=args.getString("installedDesktop") ?: return@runBlocking
        val queued=args.getString("queuedWired")=="yes"
        val name=requireNotNull(args.getString("fixtureName"))
        require(name.matches(Regex("PB-installed-[a-z0-9]{12}\\.bin")))
        val original=app.loadedPrefs()
        val pc=requireNotNull(original.filePeer)
        check(!original.verifySending && !original.verifyReceiving && original.syncTree.isEmpty() && !app.sharing.ui.value.busy)
        val cr=app.contentResolver
        val data=ByteArray(180137){(it*23+7).toByte()}
        val uri=requireNotNull(cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
            put(MediaStore.MediaColumns.DISPLAY_NAME,name);put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        var activity:ShareExperienceActivity?=null
        try {
            cr.openOutputStream(uri)!!.use{it.write(data)}
            app.settings.edit{it.copy(enhancedFiles=true,fileAddresses=it.fileAddresses+(pc.id to address),
                transferPolicy=if(queued)original.transferPolicy.copy(queueSavedSends=true,preferWired=true) else original.transferPolicy)}
            app.prefs.first{it.enhancedFiles && it.fileAddresses[pc.id]==address}
            activity=ins.startActivitySync(Intent(Intent.ACTION_SEND).setClass(app,ShareExperienceActivity::class.java)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM,uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)) as ShareExperienceActivity
            withTimeout(22000){app.enhanced.inbox.first{it!=null}}
            if(queued){
                val iface=requireNotNull(app.enhanced.wiredInterface){"Expected a real wired route"}
                android.util.Log.i("PBQueueTest","Enhanced queue using wired interface "+iface)
            }
            click("Send (1)  ·  "+Formatter.formatShortFileSize(app,data.size.toLong()))
            click(pc.name)
            suspend fun complete(sending:Boolean) {
                val transfer=withTimeout(45000){app.sharing.transfers.current.first{r->r!=null && r.sending==sending &&
                    r.files.any{it.name==name} && r.finishedAt!=0L}}!!
                assertEquals(transfer.message,TransferStage.COMPLETE,transfer.stage)
                withTimeout(10000){while(ins.shareNode("Done")==null)delay(100)}
            }
            complete(true);capture("enhanced-sent");click("Done")
            // Remove just the test's source row before the return transfer.
            cr.delete(uri,null,null)
            click("Receive files")
            withTimeout(50000){while(ins.shareNode("Accept files")==null)delay(150)}
            capture("enhanced-offer");click("Accept files")
            complete(false);capture("enhanced-received")
            cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,arrayOf("_id"),"_display_name=? AND owner_package_name=?",
                arrayOf(name,app.packageName),null)!!.use{rows->
                check(rows.moveToFirst())
                val result=android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI,rows.getLong(0))
                assertArrayEquals(data,cr.openInputStream(result)!!.use{it.readBytes()});cr.delete(result,null,null)
            }
        } finally {
            cr.delete(uri,null,null)
            withContext(Dispatchers.Main){
                if(queued)app.transferQueue.rows.value.filter{it.title==name}.forEach{app.transferQueue.remove(it.id)}
                activity?.finish()
            }
            app.settings.edit{it.copy(enhancedFiles=original.enhancedFiles,fileAddresses=original.fileAddresses,transferPolicy=original.transferPolicy)}
        }
        Unit
    }

    private suspend fun syncThroughService(pc:Peer,api:FileEndpoint) {
        val original=app.loadedPrefs()
        check(original.syncTree.isEmpty() && !original.verifySending){"An idle phone with unattended sending already enabled is required"}
        val tree=DocumentsContract.buildTreeDocumentUri(ins.context.packageName+".syncfixture","root")
        val treeId=MessageDigest.getInstance("SHA-256").digest(tree.toString().toByteArray()).hexShare()
        val service=Intent(app,FileFolderSync::class.java)
        suspend fun expectCopy(version:String) {
            val bytes=SyncFixtureProvider.document(version)
            val hash=MessageDigest.getInstance("SHA-256").digest(bytes).hexShare()
            val check=obj("tree" to treeId,"path" to "nested/sample.bin","size" to bytes.size,"hash" to hash)
            withTimeout(70000){while(!api.post("sync/check",check).b("matches"))delay(1200)}
        }
        try {
            app.contentResolver.call(tree,"first",null,null)
            app.settings.edit{it.copy(peers=it.peers+pc,fileDesktop=pc.id,syncTree=tree.toString(),syncDesktop=pc.id)}
            app.prefs.first{it.filePeer==pc}
            app.startForegroundService(service)
            expectCopy("first")
            app.contentResolver.call(tree,"second",null,null)
            expectCopy("second")
        } finally {
            app.stopService(service)
            app.settings.edit{it.copy(peers=it.peers.filterNot{p->p.id==pc.id},fileDesktop=original.fileDesktop,
                syncTree=original.syncTree,syncDesktop=original.syncDesktop)}
            app.contentResolver.call(tree,"clear",null,null)
        }
    }

    @Test fun pairedEndpoint()=runBlocking {
        val mode=args.getString("enhancedTest") ?: return@runBlocking
        val setup=wire.parseToJsonElement(app.cacheDir.resolve("enhanced-fixture.json").readText()).jsonObject
        val original=app.loadedPrefs()
        val pc=Peer(UUID.randomUUID().toString(),"Fixture desktop",setup.s("host"),41846,setup.s("pin"),setup.s("secret"))
        val usb=mode.startsWith("usb-")
        var activity:ShareExperienceActivity?=null
        if(usb) {
            app.settings.edit{it.copy(enhancedFiles=true)}
            activity=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java)
                .putExtra(ShareExperienceActivity.OPEN_SETTINGS,true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        }
        try {
            val port=if(usb){
                withContext(Dispatchers.Main){app.enhanced.usb.connect()}
                withTimeout(120000){app.enhanced.usb.port.first{it!=0}}
            }else setup.l("port").toInt()
            val api=FileEndpoint(pc,InetAddress.getByName(if(usb)"127.0.0.1" else pc.host),port)
            try {
                api.post("poll",obj("maxFiles" to 32))
                when(mode.removePrefix("usb-")){
                    "sync"->syncThroughService(pc,api)
                    "send","relay"->{
                        val files=(0..4).map{i->
                            val data=ByteArray(190000+i*27001){(it*19+i).toByte()}
                            val f=FileMeta(setup.s("prefix")+"-"+i+".bin",data.size.toLong(),"application/octet-stream",
                                MessageDigest.getInstance("SHA-256").digest(data).hexShare())
                            ShareSource(f,null){data.inputStream()}
                        }
                        api.upload(files,if(mode.endsWith("relay"))setup.s("target") else "desktop",{})
                    }
                    "receive"->{
                        val offer=withTimeout(85000){
                            var next:FileOffer?=null
                            while(next==null){
                                val poll=wire.decodeFromJsonElement<FileInbox>(api.post("poll",obj("maxFiles" to 32)))
                                next=poll.offer; if(next==null)delay(250)
                            };next
                        }
                        require(offer.files.all{it.name.startsWith(setup.s("prefix")+"-")})
                        api.download(app,offer,{},{true})
                        val cr=app.contentResolver
                        for(f in offer.files){
                            cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,arrayOf("_id"),"_display_name=? AND owner_package_name=?",
                                arrayOf(f.name,app.packageName),null)!!.use{c->
                                check(c.moveToFirst()){ "Generated file was not published" }
                                val uri=android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI,c.getLong(0))
                                val hash=cr.openInputStream(uri)!!.use{input->
                                    val sha=MessageDigest.getInstance("SHA-256");val buf=ByteArray(32768)
                                    while(true){val n=input.read(buf);if(n<0)break;sha.update(buf,0,n)};sha.digest().hexShare()
                                }
                                assertEquals(f.hash,hash);cr.delete(uri,null,null)
                            }
                        }
                    }
                    else->error("Unknown enhanced fixture mode")
                }
            } finally {api.close()}
        } finally {
            if(usb){
                withContext(Dispatchers.Main){app.enhanced.usb.close();activity?.finish()}
                app.settings.edit{it.copy(enhancedFiles=original.enhancedFiles)}
            }
        }
        Unit
    }
}
