package dev.localworkbench.phonebridge.share

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import android.net.Uri
import android.provider.DocumentsContract
import android.system.OsConstants.*
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DesktopFolderDeviceTest {
    @Test fun grantedTreeRandomAccessAndRevocation() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cr = ctx.contentResolver
        val pkg = ctx.packageName + ".test"
        val id = UUID.randomUUID().toString()
        val control = Uri.parse("content://" + pkg + ".syncfixture")
        val tree = DocumentsContract.buildTreeDocumentUri(pkg + ".folders", "root/" + id)
        val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        cr.call(control, "grant-folder", id, null)
        var revoked = false
        val files = TreeFiles(cr, tree, 1)
        fun request(op: String, vararg fields: Pair<String, Any?>, edit: Boolean = true) =
            files.execute(obj("op" to op, *fields), edit)
        fun errno(expected: Int, block: () -> Unit) {
            try { block(); fail("Expected errno " + expected) } catch (e: FolderError) { assertEquals(expected, e.number) }
        }
        try {
            cr.takePersistableUriPermission(tree, modes)
            assertTrue(cr.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
            assertTrue(request("stat", "path" to "/").b("dir"))
            errno(EINVAL) { request("stat", "path" to "/../sibling") }
            errno(EROFS) { request("mkdir", "path" to "/denied", edit=false) }
            request("mkdir", "path" to "/sub")
            val handle = request("create", "path" to "/sample", "write" to true, "read" to true).l("handle")
            val offset = 1024L * 1024 * 3 + 17
            val data = byteArrayOf(3, 5, 8, 13)
            request("write", "handle" to handle, "data" to Base64.encodeToString(data, Base64.NO_WRAP), "offset" to offset)
            request("fsync", "handle" to handle)
            val read = request("read", "handle" to handle, "offset" to offset, "length" to 4)
            assertArrayEquals(data, Base64.decode(read.s("data"), Base64.NO_WRAP))
            assertTrue(request("read", "handle" to handle, "offset" to offset, "length" to 4, "version" to read.s("version")).b("unchanged"))
            request("truncate", "handle" to handle, "offset" to 31)
            request("close", "handle" to handle)
            request("rename", "path" to "/sample", "to" to "/sub/edited")
            assertEquals(31L, request("stat", "path" to "/sub/edited").l("size"))
            errno(ENOTEMPTY) { request("rmdir", "path" to "/sub") }
            val replacement = request("create", "path" to "/sub/tmp", "write" to true).l("handle")
            request("close", "handle" to replacement)
            request("rename", "path" to "/sub/tmp", "to" to "/sub/edited")
            assertEquals(0L, request("stat", "path" to "/sub/edited").l("size"))
            assertEquals(listOf("edited"), request("list", "path" to "/sub", "start" to 0).getValue("names").jsonArray.map { it.jsonPrimitive.content })
            val opened = request("open", "path" to "/sub/edited", "read" to true).l("handle")
            cr.call(control, "revoke-folder", id, null); revoked = true
            assertFalse(cr.persistedUriPermissions.any { it.uri == tree })
            val denied = runCatching { request("read", "handle" to opened, "offset" to 0, "length" to 1) }.exceptionOrNull()
            assertTrue("Android must enforce revocation on an open handle: " + denied, denied is SecurityException)
        } finally {
            files.close()
            if (!revoked) cr.call(control, "revoke-folder", id, null)
        }
    }

    /** Exposes only generated documents and a generated contact card for the desktop backup test. */
    @Test fun pairedDesktopBackup() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalBackup")=="yes")
        val inst=InstrumentationRegistry.getInstrumentation()
        val app=inst.targetContext.applicationContext as SharingApplication
        val prefs=runBlocking {app.loadedPrefs()}
        val pc=requireNotNull(prefs.peer)
        check(app.desktopFolder.grant.value==null)
        val id=UUID.randomUUID().toString()
        val pkg=app.packageName+".test"
        val cr=app.contentResolver
        val control=Uri.parse("content://"+pkg+".syncfixture")
        val tree=DocumentsContract.buildTreeDocumentUri(pkg+".folders","root/"+id)
        val modes=Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val files=TreeFiles(cr,tree,0)
        fun exec(op:String,vararg fields:Pair<String,Any?>)=files.execute(obj("op" to op,*fields),true)
        fun read(path:String,length:Int):ByteArray {
            val h=exec("open","path" to path,"read" to true).l("handle")
            return try { Base64.decode(exec("read","handle" to h,"length" to length,"offset" to 0).s("data"),Base64.NO_WRAP) }
            finally {exec("close","handle" to h)}
        }
        val card=ContactCard(name="Generated backup "+id.take(8))
        val finished=java.io.File(app.cacheDir,"backup-verified-"+id)
        cr.call(control,"grant-folder",id,null)
        try {
            cr.takePersistableUriPermission(tree,modes)
            runBlocking { app.settings.edit { p->p.copy(personal=p.personal.copy(card=card),
                recordBackupPeers=p.recordBackupPeers+(pc.id to pc.pin),recordRestorePeers=p.recordRestorePeers+(pc.id to pc.pin)) } }
            exec("mkdir","path" to "/Documents")
            for((path,bytes) in listOf("/Documents/generated.txt" to "Generated before backup","/Documents/untouched.txt" to "Generated sibling")) {
                val h=exec("create","path" to path,"write" to true).l("handle")
                exec("write","handle" to h,"offset" to 0,"data" to Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP))
                exec("close","handle" to h)
            }
            app.startActivity(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            inst.runOnMainSync { app.recover();app.desktopFolder.select(pc,tree,modes,true) }
            inst.sendStatus(1,Bundle().apply {putString("backupFixture",id)})
            val until=SystemClock.elapsedRealtime()+420_000
            while(SystemClock.elapsedRealtime()<until && !finished.exists())Thread.sleep(250)
            check(SystemClock.elapsedRealtime()<until){"Timed out waiting for desktop backup round trip"}
            assertEquals("Generated before backup",read("/Documents/generated.txt",64).toString(Charsets.UTF_8))
            assertEquals("Keep this edit",read("/Documents/untouched.txt",64).toString(Charsets.UTF_8))
            assertEquals(card,app.prefs.value.personal.card)
        } finally {
            finished.delete()
            inst.runOnMainSync {if(app.desktopFolder.grant.value?.tree==tree)app.desktopFolder.stop()}
            runBlocking {app.settings.edit {p->
                fun restored(current:Map<String,String>,was:Map<String,String>)=(current-pc.id)+was.filterKeys{it==pc.id}
                p.copy(personal=if(p.personal.card in listOf(card,ContactCard(name="Generated backup edited")))p.personal.copy(card=prefs.personal.card) else p.personal,
                    recordBackupPeers=restored(p.recordBackupPeers,prefs.recordBackupPeers),recordRestorePeers=restored(p.recordRestorePeers,prefs.recordRestorePeers))
            }}
            files.close();cr.call(control,"revoke-folder",id,null)
        }
    }

    /** Paired hardware probe, driven by the real desktop mount. Never exposes an existing handset folder. */
    @Test fun pairedDesktopMount() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalMount") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as SharingApplication
        val pc = requireNotNull(runBlocking { app.loadedPrefs() }.peer)
        check(app.desktopFolder.grant.value == null) { "A folder is already shared on this phone" }
        val cr = app.contentResolver
        val pkg = app.packageName + ".test"
        val id = UUID.randomUUID().toString()
        val control = Uri.parse("content://" + pkg + ".syncfixture")
        val tree = DocumentsContract.buildTreeDocumentUri(pkg + ".folders", "root/" + id)
        val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val files = TreeFiles(cr, tree, 0)
        fun execute(op: String, vararg fields: Pair<String, Any?>) = files.execute(obj("op" to op, *fields), true)
        cr.call(control, "grant-folder", id, null)
        try {
            cr.takePersistableUriPermission(tree, modes)
            val source = execute("create", "path" to "/fixture.bin", "read" to true, "write" to true).l("handle")
            val bytes = ByteArray(32768) { (it * 19 + 11).toByte() }
            for (i in 0 until 8) execute("write", "handle" to source, "offset" to i.toLong() * bytes.size,
                "data" to Base64.encodeToString(bytes, Base64.NO_WRAP))
            execute("close", "handle" to source)
            app.startActivity(Intent(app, ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            inst.runOnMainSync { app.recover(); app.desktopFolder.select(pc, tree, modes, true) }
            inst.sendStatus(1, Bundle().apply { putString("fixture", id) })
            val until = SystemClock.elapsedRealtime() + 240_000
            var verified = false
            while (SystemClock.elapsedRealtime() < until) {
                if (runCatching { execute("stat", "path" to "/complete") }.isSuccess) {
                    val file = execute("open", "path" to "/verified/edited.bin", "read" to true).l("handle")
                    val read = execute("read", "handle" to file, "offset" to 100001, "length" to 11)
                    assertArrayEquals("PhoneBridge".toByteArray(), Base64.decode(read.s("data"), Base64.NO_WRAP))
                    execute("close", "handle" to file)
                    verified = true
                    break
                }
                Thread.sleep(400)
            }
            assertTrue("Timed out waiting for the desktop mount to verify the fixture", verified)
        } finally {
            inst.runOnMainSync { if (app.desktopFolder.grant.value?.tree == tree) app.desktopFolder.stop() }
            files.close()
            cr.call(control, "revoke-folder", id, null)
        }
    }
}
