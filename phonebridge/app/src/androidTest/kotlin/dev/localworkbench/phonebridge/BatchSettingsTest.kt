package dev.localworkbench.phonebridge

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.share.shareNode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

class BatchSettingsTest {
    @Test fun editLimitInSharingSettings(){
        val ins=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("batchSettings")=="yes")
        val app=ins.targetContext.applicationContext as Bridge
        val original=runBlocking{app.loadedPrefs().maxFiles}
        val a=ins.startActivitySync(Intent(app,ShareExperienceActivity::class.java).putExtra(ShareExperienceActivity.OPEN_SETTINGS,true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ShareExperienceActivity
        suspend fun node(text:String):AccessibilityNodeInfo=withTimeout(15_000){
            while(true){
                val n=ins.shareNode(text)
                if(n!=null)return@withTimeout n;delay(100)
            };error("unreachable")
        }
        fun click(n:AccessibilityNodeInfo){check(generateSequence(n){it.parent}.first{it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))}
        try {runBlocking {
            click(node("Files per transfer"));val edit=withTimeout(6000){while(true){
                val n=ins.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val root=ins.uiAutomation.rootInActiveWindow
                fun field(x:AccessibilityNodeInfo):AccessibilityNodeInfo?=if(x.isEditable)x else (0 until x.childCount).firstNotNullOfOrNull{j->x.getChild(j)?.let(::field)}
                val f=n?.takeIf{it.isEditable} ?: root?.takeIf{it.packageName==app.packageName}?.let(::field)
                if(f!=null)return@withTimeout f;delay(100)
            };error("unreachable")}
            fun enter(s:String){check(edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,s)}))}
            enter("2049");delay(150);check(generateSequence(node("Save")){it.parent}.none{it.isClickable && it.isEnabled})
            enter("1500");delay(200);val save=node("Save")
            check(ins.uiAutomation.rootInActiveWindow.packageName==app.packageName)
            val capture=requireNotNull(ins.uiAutomation.takeScreenshot());app.cacheDir.resolve("pb-limit-ui.png").outputStream().use{capture.compress(Bitmap.CompressFormat.PNG,100,it)};capture.recycle()
            click(save);withTimeout(5000){app.settings.flow.first{it.fileLimit==1500}};node("1500 on this device")
        }}finally{runBlocking{app.settings.edit{it.copy(maxFiles=original)}};ins.runOnMainSync{a.finish()}}
    }
}
