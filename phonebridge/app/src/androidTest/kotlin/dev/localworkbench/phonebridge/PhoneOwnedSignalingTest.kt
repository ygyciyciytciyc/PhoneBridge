package dev.localworkbench.phonebridge

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import java.util.UUID
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in hardware check. Only uniquely named test rows travel over the authenticated bridge. */
class PhoneOwnedSignalingTest {
    @Test fun selectedDesktopAcknowledgesContactNoticeAndIncomingCall(){
        val ins=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("phoneOwnedSignaling")=="yes")
        val app=ins.targetContext.applicationContext as Bridge
        val audible=InstrumentationRegistry.getArguments().getString("audibleRingtone")=="yes"
        val id="pb-synthetic-"+UUID.randomUUID();val row=obj("id" to id,"name" to "PhoneBridge connection test")
        runBlocking {
            check(app.loadedPrefs().peer!=null && !app.personalCallInProgress)
            app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            withTimeout(175_000){app.link.ui.first{it.authenticated && app.link.wifi.route?.owner==true}}
            delay(6000)
            suspend fun packet(t:String,p:JsonObject)=withContext(Dispatchers.Main){check(app.link.wifi.route?.owner==true && app.link.confirmed(Frame(t,p),6000)){"Missing desktop acknowledgment for $t"}}
            suspend fun rowChange(t:String,remove:Boolean){
                val tx=UUID.randomUUID().toString();packet(t,obj("tx" to tx,"stage" to "begin","full" to false))
                packet(t,if(remove)obj("tx" to tx,"stage" to "delete","ids" to JsonArray(listOf(JsonPrimitive(id)))) else
                    obj("tx" to tx,"stage" to "rows","rows" to JsonArray(listOf(row))))
                packet(t,obj("tx" to tx,"stage" to "commit"))
            }
            var contact=false;var notice=false;var ringing=false
            fun call(state:String)=obj("id" to id,"state" to state,"direction" to "incoming","provider" to "fixture","protected" to !audible,"createdAt" to System.currentTimeMillis(),"capabilities" to JsonArray(emptyList()))
            try {
                contact=true;rowChange("contacts.updated",false)
                notice=true;packet("notification.posted",obj("id" to id,"title" to "PhoneBridge connection test"))
                check(!app.personalCallInProgress);ringing=true;packet("call.incoming",call("INCOMING"))
                if(audible)delay(5500)
            } finally {
                if(ringing){packet("call.ended",call("DISCONNECTED"));rowChange("history.updated",true)}
                if(notice)packet("notification.removed",obj("id" to id))
                if(contact)rowChange("contacts.deleted",true)
            }
            val result=android.os.Bundle().apply{putString("phoneOwnedSignaling","contact,notification,incoming-call,end-call,cleanup acknowledged")};ins.sendStatus(0,result)
        }
    }
}
