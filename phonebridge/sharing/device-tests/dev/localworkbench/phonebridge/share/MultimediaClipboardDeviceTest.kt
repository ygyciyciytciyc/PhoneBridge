package dev.localworkbench.phonebridge.share

import android.content.*
import android.database.sqlite.SQLiteDatabase
import android.provider.OpenableColumns
import android.provider.Settings
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MultimediaClipboardDeviceTest {
    private val ins get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=ins.targetContext.applicationContext as SharingApplication
    private val png="iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a4R8AAAAASUVORK5CYII="
    @Test fun richContentHistorySurvivesRestartAndExpiresPinnedEntries() {
        val file=File(app.noBackupFilesDir,"test-clipboard-"+UUID.randomUUID()+".sqlite")
        var time=1000L
        val formatted=ClipboardContent("PB bold","<strong>PB bold</strong>")
        val image=ClipboardContent(files=listOf(ClipboardFile("PB.png","image/png",png)),image=true)
        try {
            val id=ClipboardHistory(app,file.name){time}.use{history->
                assertEquals(formatted,ClipboardContent.fromPacket(formatted.packet()))
                assertEquals(image,ClipboardContent.fromPacket(image.packet()))
                assertNull(ClipboardContent.fromPacket(obj("clip" to obj("files" to ids(listOf("../a"))))))
                assertFalse(image.copy(files=listOf(image.files.single().copy(name="../bad.png"))).valid())
                assertFalse(image.copy(files=listOf(image.files.single().copy(data="AAAA"))).valid())
                val saved=requireNotNull(history.remember(formatted,1))
                assertEquals(saved,history.remember(formatted,1))
                history.edit(saved,pin=true)
                history.remember(image,0)
                assertEquals(listOf(saved),history.list("BOLD").map{it.id})
                saved
            }
            ClipboardHistory(app,file.name){time}.use {history->
                assertTrue(history.list().first().pinned)
                assertEquals(formatted,history.get(id))
                time+=60_001
                assertNull(history.get(id))
                val remaining=history.list().single()
                assertEquals("Image",remaining.format)
                history.edit(remaining.id)
                assertTrue(history.list().isEmpty())
                val blob=ClipboardFile("full.bin","application/octet-stream",Base64.getEncoder().encodeToString(ByteArray(ClipboardContent.MAX_BYTES){(it%251).toByte()}))
                val full=ClipboardContent(files=listOf(blob))
                assertEquals(full,history.get(requireNotNull(history.remember(full,0))))
                assertFalse(full.copy(files=listOf(blob,ClipboardFile("extra.bin","application/octet-stream","AQ=="))).valid())
            }
        } finally {SQLiteDatabase.deleteDatabase(file)}
    }

    /** The host provides a private desktop Wayland seat and restores the selected keyboard. */
    @Test fun selectedKeyboardAndPairedDesktopExchangeGeneratedMedia() {
        val token=InstrumentationRegistry.getArguments().getString("clipboardFixture")
        assumeTrue(token!=null && PersonalLimits.id(token))
        val marker="PB-"+requireNotNull(token)
        val key=ComponentName.unflattenFromString(Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD))
        assertEquals(ComponentName(app,ClipboardKeyboard::class.java),key)
        val dir=File(app.cacheDir,"clipboard-qa-"+token).apply{mkdirs()}
        fun phase(name:String){File(dir,"phase").writeText(name)}
        suspend fun waitFor(label:String,ms:Long=35000,predicate:()->Boolean) {
            val ready=withTimeoutOrNull(ms){while(!predicate())delay(100);true}
            assertEquals(label,true,ready)
        }
        val manager=app.getSystemService(ClipboardManager::class.java)
        val clip=app.personal.clip
        val created=mutableSetOf<String>()
        fun ownedId()=manager.primaryClipDescription?.extras?.getString("dev.localworkbench.phonebridge.CLIP_ENTRY")
        ActivityScenario.launch(ShareExperienceActivity::class.java).use {
            runBlocking {withContext(Dispatchers.Main.immediate){
                val original=app.loadedPrefs()
                try{
                    waitFor("Share focused"){clip.focused}
                    manager.setPrimaryClip(ClipData.newPlainText(marker,marker+" initial"))
                    waitFor("Synthetic baseline on Android"){manager.primaryClip?.getItemAt(0)?.text.toString()==marker+" initial"}
                    app.settings.edit{it.copy(verifySending=false,verifyReceiving=false,personal=it.personal.copy(clipboard=true,clipboardPC="",clipboardLock=false,clipboardBackground=true))}
                    app.prefs.first{it.personal.clipboard && it.personal.clipboardBackground && !it.verifySending && !it.verifyReceiving}
                    phase("connect")
                    app.recover()
                    waitFor("Paired PC authenticated and allowed",75000){app.link.authenticated && app.link.desktop?.clipboardAllowed==true}
                    val peer=app.link.peerId
                    assertTrue("Rich desktop",app.link.desktop?.clipboardRich==true)
                    assertTrue("Start encrypted sync",clip.startPC(peer,true))
                    phase("source-sensitive")
                    waitFor("Sensitive test copy in background"){!clip.focused && manager.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)==true}
                    delay(450)
                    assertTrue(app.clipboardHistory.list(marker+" sensitive").isEmpty())
                    phase("source-html")
                    waitFor("Other app HTML captured"){app.clipboardHistory.list(marker+" from keyboard").size==1}
                    assertEquals(peer,clip.target.value)
                    val captured=app.clipboardHistory.list(marker+" from keyboard").single()
                    File(dir,"device-kind").writeText(captured.format+"; native HTML="+(manager.primaryClip?.getItemAt(0)?.htmlText!=null))
                    phase("receive-image")
                    waitFor("Native image received"){
                        manager.primaryClipDescription?.hasMimeType("image/png")==true && ownedId()!=null
                    }
                    var uri=requireNotNull(manager.primaryClip?.getItemAt(0)?.uri)
                    assertEquals("image/png",app.contentResolver.getType(uri))
                    assertArrayEquals(Base64.getDecoder().decode(png)+token.toByteArray(),app.contentResolver.openInputStream(uri)!!.use{it.readBytes()})
                    created+=requireNotNull(ownedId())
                    phase("receive-file")
                    waitFor("Desktop file reference received"){
                        val id=ownedId()
                        id!=null && app.clipboardHistory.get(id)?.files?.firstOrNull()?.name==marker+"-desktop.bin"
                    }
                    uri=requireNotNull(manager.primaryClip?.getItemAt(0)?.uri)
                    val expected=ByteArray(660000){(it%251).toByte()}
                    assertArrayEquals(expected,app.contentResolver.openInputStream(uri)!!.use{it.readBytes()})
                    app.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)!!.use{assertTrue(it.moveToFirst());assertEquals(marker+"-desktop.bin",it.getString(0))}
                    created+=requireNotNull(ownedId())
                    phase("source-file")
                    waitFor("External URI captured"){app.clipboardHistory.list(marker+".bin").isNotEmpty()}
                    val testOrdinary=InstrumentationRegistry.getArguments().getString("ordinaryKeyboard")=="true"
                    phase("ordinary-keyboard")
                    if(testOrdinary)waitFor("Background receive with original keyboard") {
                        val selected=ComponentName.unflattenFromString(Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD))
                        selected!=key && app.clipboardHistory.list(marker+" regular keyboard").isNotEmpty()
                    }
                    assertFalse(clip.focused)
                    phase("show-history")
                    waitFor("Share returned"){clip.focused}
                    if(testOrdinary)assertEquals(marker+" regular keyboard",manager.primaryClip?.getItemAt(0)?.text?.toString())
                    app.personal.navigate.value=PersonalMode.CLIP
                    withContext(Dispatchers.IO) {
                        waitFor("History button"){ins.shareNode("Clipboard history")!=null}
                        var button=ins.shareNode("Clipboard history")
                        while(button!=null && !button.isClickable)button=button.parent
                        assertTrue("Open history",button?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true)
                        fun editable(n:AccessibilityNodeInfo?):AccessibilityNodeInfo?{
                            if(n==null || n.packageName!=app.packageName)return null
                            if(n.isEditable)return n
                            for(i in 0 until n.childCount)editable(n.getChild(i))?.let{return it}
                            return null
                        }
                        waitFor("Search field"){editable(ins.uiAutomation.rootInActiveWindow)!=null}
                        val search=editable(ins.uiAutomation.rootInActiveWindow)!!
                        assertTrue("Filter history",search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,marker)
                        }))
                        waitFor("Generated file displayed"){ins.shareNode(marker+".bin")!=null}
                        var scroll=ins.shareNode(marker+".bin")?.parent
                        while(scroll!=null && !scroll.isScrollable)scroll=scroll.parent
                        scroll?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        delay(350)
                        val labels=mutableListOf<String>()
                        fun collect(n:AccessibilityNodeInfo?){
                            if(n==null || n.packageName!=app.packageName)return
                            val label=n.text?.toString().orEmpty()
                            if(label.contains(marker) || label in setOf("Copy","Pin","Edit","Search clipboard history") || label.contains(" · Expires "))labels+=label
                            for(i in 0 until n.childCount)collect(n.getChild(i))
                        }
                        collect(ins.uiAutomation.rootInActiveWindow)
                        assertTrue(labels.any{it.startsWith(marker) && it!=marker})
                        File(dir,"hierarchy.txt").writeText(labels.joinToString("\n"))
                    }
                    phase("ui-ready")
                    waitFor("Visual check finished",30000){File(dir,"ui-checked").exists()}
                    val item=app.clipboardHistory.list(marker+" from keyboard").single()
                    app.clipboardHistory.edit(item.id,pin=true)
                    assertTrue(app.clipboardHistory.list(marker+" from keyboard").single().pinned)
                    app.settings.edit{it.copy(personal=it.personal.copy(clipboardBlocked=it.personal.clipboardBlocked+peer))}
                    waitFor("Revocation stops active session"){clip.target.value.isEmpty()}
                    phase("passed")
                } finally {
                    clip.end()
                    val owned=ownedId()
                    if(owned!=null && app.clipboardHistory.get(owned)?.label?.startsWith(marker)==true)created+=owned
                    if(owned in created || manager.primaryClipDescription?.label==marker)manager.clearPrimaryClip()
                    created+=app.clipboardHistory.list(marker).map{it.id}
                    created.forEach{app.clipboardHistory.edit(it)}
                    app.settings.edit{it.copy(verifySending=original.verifySending,verifyReceiving=original.verifyReceiving,personal=original.personal)}
                    phase("restored")
                }
            }}
        }
    }
}
