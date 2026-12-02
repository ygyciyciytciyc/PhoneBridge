package dev.localworkbench.phonebridge.share

import android.content.Intent
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in visual check. Only capture our window. Sample receipts are held in memory and restored. */
class ShareAppearanceTest {
    @Test fun sharingScreensKeepTheirActions() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shareVisual")=="yes")
        val ins=InstrumentationRegistry.getInstrumentation();val app=ins.targetContext.applicationContext as SharingApplication
        val s=app.sharing;check(!s.ui.value.busy && !s.ui.value.preparing && s.ui.value.files.isEmpty())
        val a=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        val original=s.transfers.recent.value;val dir=app.cacheDir.resolve("pb-visual-test").apply{mkdirs()}
        suspend fun node(label:String):AccessibilityNodeInfo=withTimeout(12_000){
            while(true){ins.shareNode(label)?.let{return@withTimeout it};delay(100)};error("missing $label")
        }
        suspend fun click(label:String){val n=node(label);check(generateSequence(n){it.parent}.first{it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))}
        suspend fun capture(name:String,label:String){node(label);delay(350);check(ins.uiAutomation.rootInActiveWindow?.packageName==app.packageName)
            val shot=requireNotNull(ins.uiAutomation.takeScreenshot());dir.resolve(name+".png").outputStream().use{check(shot.compress(Bitmap.CompressFormat.PNG,100,it))};shot.recycle()}
        try{runBlocking {
            capture("home","PhoneBridge Share");click("Sharing settings");capture("settings","Files per transfer");click("Back")
            click("Clipboard");capture("clipboard","Require biometrics");click("Back")
            val now=System.currentTimeMillis();s.transfers.recent.value=listOf("Shared text.txt","Trip photos.zip","Field notes.pdf").mapIndexed{i,name->
                val bytes=listOf(78L,465920L,18432L)[i];TransferDetails(java.util.UUID.randomUUID().toString(),if(i==1)"Galaxy S24 FE" else "CachyOS",i!=1,
                    listOf(FileMeta(name,bytes,"application/octet-stream")),TransferStage.COMPLETE,bytes,finishedAt=now-if(i==2)86400000L else 0L)
            }
            click("Transfers");capture("transfers","Trip photos.zip");click("Devices");capture("devices","Pair a phone with QR");click("Home")
            withContext(Dispatchers.Main){s.select(emptyList(),"PhoneBridge visual test")};capture("send-files","Shared text.txt")
        }}finally{ins.runOnMainSync{s.transfers.recent.value=original;s.clear();a.finish()}}
    }
}
