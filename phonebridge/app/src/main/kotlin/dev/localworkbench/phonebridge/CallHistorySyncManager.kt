package dev.localworkbench.phonebridge

import android.Manifest.permission.READ_CALL_LOG
import android.provider.CallLog.Calls
import kotlinx.serialization.json.*

class CallHistorySyncManager(private val app:Bridge,private val resolver:android.content.ContentResolver=app.contentResolver) {
    suspend fun rows():Pair<String,Map<String,JsonObject>> {
        if(app.permissions.has(READ_CALL_LOG)) runCatching { readSystem() }.getOrNull()?.let { return "android" to it }
        val result=linkedMapOf<String,JsonObject>()
        var skip=0
        while(true) {
            val page=app.db.journal().observed(0,200,skip)
            page.forEach { row->val s=wire.decodeFromString<CallSession>(row.body)
                result[row.id]=obj("id" to row.id,"name" to s.contactName,"number" to s.number,"direction" to s.direction,
                    "at" to s.createdAt,"duration" to (s.connectedAt?.let { ((s.endedAt?:it)-it)/1000 }?:0),
                    "state" to s.state.name,"sim" to s.simId,"provider" to s.provider) }
            if(page.size<200) break; skip+=page.size
        }
        return "observed" to result
    }
    internal fun readSystem():Map<String,JsonObject> {
        val result=linkedMapOf<String,JsonObject>()
        resolver.query(Calls.CONTENT_URI,arrayOf(Calls._ID,Calls.NUMBER,Calls.NUMBER_PRESENTATION,
            Calls.CACHED_NAME,Calls.TYPE,Calls.DATE,Calls.DURATION,Calls.PHONE_ACCOUNT_ID),null,null,null)?.use { c->
            while(c.moveToNext()) {
                val id="android-"+c.getString(0); val allowed=c.getInt(2)==Calls.PRESENTATION_ALLOWED
                val type=when(c.getInt(4)) { Calls.INCOMING_TYPE->"incoming"; Calls.OUTGOING_TYPE->"outgoing"; Calls.MISSED_TYPE->"missed";
                    Calls.REJECTED_TYPE->"rejected"; Calls.BLOCKED_TYPE->"blocked"; Calls.VOICEMAIL_TYPE->"voicemail"; else->"other" }
                result[id]=obj("id" to id,"number" to c.getString(1).takeIf { allowed },"name" to c.getString(3).takeIf { allowed },
                    "type" to type,"at" to c.getLong(5),"duration" to c.getLong(6),"sim" to c.getString(7),"provider" to "cellular")
            }
        } ?: error("History provider unavailable")
        return result
    }
}
