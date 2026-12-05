package dev.localworkbench.phonebridge.share

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class PhoneClipboardPeerTest {
    private fun sample(tag:String, step:Int):ClipboardContent {
        val name="$tag-$step"
        fun file(ext:String, mime:String, data:ByteArray) =
            ClipboardFile("$name.$ext",mime,Base64.getEncoder().encodeToString(data))
        return when(step/2) {
            0 -> ClipboardContent("$name café 📞\n")
            1 -> ClipboardContent("$name bold", "<b>$name</b> <i>bold</i>")
            2 -> {
                val bitmap=Bitmap.createBitmap(23,17,Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(0xff000000.toInt() or (name.hashCode() and 0xffffff))
                val bytes=ByteArrayOutputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it));it.toByteArray() }
                bitmap.recycle()
                ClipboardContent(files=listOf(file("png","image/png",bytes)),image=true)
            }
            else -> {
                val bytes=ByteArray(660_123).also(java.util.Random(name.hashCode().toLong())::nextBytes)
                ClipboardContent(files=listOf(file("bin","application/octet-stream",bytes),file("txt","text/plain",name.toByteArray())))
            }
        }
    }

    @Test fun exchangeNativeClipboard() {
        val args=InstrumentationRegistry.getArguments()
        val role=args.getString("clipRole").orEmpty()
        assumeTrue(role=="s26" || role=="s24")
        val tag=args.getString("clipTag").orEmpty()
        require(tag.matches(Regex("PBclip[0-9a-f]{12}")))
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SharingApplication
        val manager=app.getSystemService(ClipboardManager::class.java)
        val history=app.clipboardHistory
        val owner=role=="s26"
        val verifyReturn=owner && args.getString("verifyReturn")=="yes"
        val p=runBlocking {app.loadedPrefs()}
        val peer=p.shareContacts.single {digest(it.key.toByteArray())==args.getString("clipPeer")}
        val clip=app.personal.clip
        fun announce(s:String) { android.util.Log.i("PBPeerClipboard","$tag $role $s") }
        fun copy(value:ClipboardContent) {
            val selection=if(value.files.isEmpty()) {
                if(value.html.isEmpty())ClipData.newPlainText(tag,value.text) else ClipData.newHtmlText(tag,value.text,value.html)
            } else {
                val id=requireNotNull(history.remember(value,30))
                fun item(i:Int)=ClipData.Item(Uri.Builder().scheme("content").authority(app.packageName+".clipboard").appendPath(id).appendPath(i.toString()).build())
                val mime=if(value.image)"image/png" else ClipDescription.MIMETYPE_TEXT_URILIST
                ClipData(tag,arrayOf(mime),item(0)).apply { for(i in 1 until value.files.size)addItem(item(i)) }
            }
            manager.setPrimaryClip(selection)
        }
        // Read back the native OS selection, including names, MIME and bytes served to paste targets.
        fun observed(expected:ClipboardContent, received:Boolean):Boolean {
            val desc=manager.primaryClipDescription ?:return false
            if(received && desc.extras?.getString("dev.localworkbench.phonebridge.CLIP_ENTRY")==null)return false
            val data=manager.primaryClip ?:return false
            if(data.itemCount!=maxOf(1,expected.files.size))return false
            if(expected.files.isEmpty())return data.getItemAt(0).text.toString()==expected.text &&
                data.getItemAt(0).htmlText.orEmpty()==expected.html && desc.hasMimeType(if(expected.html.isEmpty())"text/plain" else "text/html")
            if(!desc.hasMimeType(if(expected.image)"image/png" else ClipDescription.MIMETYPE_TEXT_URILIST))return false
            return expected.files.withIndex().all { (i,f)->
                val u=data.getItemAt(i).uri ?:return@all false
                val name=app.contentResolver.query(u,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst())it.getString(0) else null }
                if(name!=f.name || app.contentResolver.getType(u)!=f.mime)return@all false
                val actual=app.contentResolver.openInputStream(u)?.use{it.readBytes()} ?:return@all false
                actual.contentEquals(Base64.getDecoder().decode(f.data))
            }
        }
        suspend fun await(label:String, timeout:Long=45_000, ready:()->Boolean) {
            check(withTimeoutOrNull(timeout){while(!ready())delay(125);true}==true) {
                "$label timed out (focused=${clip.focused}, busy=${app.personal.busy.value}, message=${app.personal.message.value.take(100)})"
            }
        }
        val initial=ClipboardContent("$tag owner ready")
        val receipt=ClipboardContent("$tag all received")
        ActivityScenario.launch(ShareExperienceActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            runBlocking {withContext(Dispatchers.Main.immediate) {
                try {
                    await("Share window focus"){clip.focused}
                    check(!app.personalCallInProgress && !p.verifySending && !p.verifyReceiving && !p.personal.clipboardLock)
                    check(clip.permitted(peer.key) && app.sharing.nearby())
                    clip.end()
                    app.settings.edit{it.copy(personal=it.personal.copy(clipboard=true,clipboardPC=""))}
                    app.prefs.first{it.personal.clipboard && it.personal.clipboardPC.isEmpty()}
                    copy(if(owner)initial else ClipboardContent("$tag receiver ready"))
                    app.personal.navigate.value=PersonalMode.CLIP
                    await("Clipboard page"){app.personal.navigate.value==null && clip.focused}
                    if(verifyReturn) {
                        await("Initial authenticated desktop",80_000){app.link.authenticated && app.link.wifi.route?.owner==false}
                        announce("desktop-before")
                    }
                    announce("ready")
                    if(owner) {
                        app.personal.arm(PersonalMode.SYNC)
                        await("Saved peer discoverable",45_000){peer.key in app.sharing.reachable.value}
                        app.personal.saved(peer)
                        announce("offered")
                    } else {
                        await("Saved phone offer",90_000){app.personal.approval.value.isNotEmpty()}
                        // Let Compose give the consent window focus before accepting its generated offer.
                        withTimeoutOrNull(4000){while(clip.focused && app.personal.approval.value.isNotEmpty())delay(50)}
                        if(app.personal.approval.value.isNotEmpty())app.personal.respond(true)
                        announce("accepted")
                    }
                    await("Peer selected",90_000){clip.target.value==peer.key}
                    announce("peer-selected")
                    if(!owner)await("Owner baseline over direct group",100_000){observed(initial,true)}
                    for(step in 0..7) {
                        val value=sample(tag,step)
                        val sent=owner==(step%2==1)
                        if(sent)copy(value)
                        await("OS clipboard at step $step",if(step==0)110_000 else 25_000){observed(value,!sent)}
                        val digest=MessageDigest.getInstance("SHA-256").digest(wire.encodeToString(value).toByteArray()).hexShare()
                        announce("PASS $step ${if(sent)"source" else "received"} ${value.format} $digest")
                    }
                    if(owner)await("Final file receipt"){observed(receipt,true)} else {copy(receipt);delay(2200)}
                } finally {
                    app.personal.cancelExchange()
                    withTimeoutOrNull(10_000){app.personal.busy.first{!it}}
                    val owned=manager.primaryClipDescription?.extras?.getString("dev.localworkbench.phonebridge.CLIP_ENTRY")
                    val entries=history.list(tag)
                    if(manager.primaryClipDescription?.label==tag || entries.any{it.id==owned})manager.clearPrimaryClip()
                    entries.forEach{history.edit(it.id)}
                    app.settings.edit{it.copy(personal=it.personal.copy(clipboard=p.personal.clipboard,clipboardPC=p.personal.clipboardPC))}
                }
                if(verifyReturn) {
                    await("Automatic return to the enrolled desktop",110_000){app.link.authenticated && app.link.wifi.route?.owner==false && app.link.statusAt>0 && app.link.beatAt>0}
                    announce("desktop-after")
                    delay(7000) // The USB observer verifies the production desktop acknowledgment while the fixture is still running.
                }
            }}
        }
    }
}
