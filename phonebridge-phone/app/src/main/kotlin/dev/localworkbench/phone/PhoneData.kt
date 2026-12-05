package dev.localworkbench.phone

import androidx.core.content.edit

import android.Manifest.permission.*
import android.content.*
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.BlockedNumberContract
import android.provider.CallLog.Calls
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.VoicemailContract.Voicemails
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import org.json.JSONArray
import org.json.JSONObject

fun Context.granted(p:String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
data class PersonRow(val id:Long,val lookup:String,val name:String,val number:String,val label:String,val photo:String?,val favorite:Boolean)
data class Recent(val id:Long,val number:String,val name:String,val kind:Int,val date:Long,val duration:Long,val sim:String,val video:Boolean,val presentation:Int) {
    val group get()=if(presentation==TelecomManager.PRESENTATION_ALLOWED && number.isNotEmpty()) numberKey(number) else "private-$id"
    val caller get()=name.ifBlank { if(presentation==TelecomManager.PRESENTATION_ALLOWED && number.isNotBlank()) number else "Private caller" }
}
data class MailRow(val id:Long,val number:String,val date:Long,val duration:Long,val audio:Boolean)
data class Reputation(val label:String,val level:Int,val source:String? = null)
fun numberKey(s:String) = PhoneNumberUtils.normalizeNumber(s)
fun Cursor.str(i:Int) = if(isNull(i)) "" else getString(i).orEmpty()
fun kindLabel(type:Int) = when(type) {
    Calls.INCOMING_TYPE->"Incoming"; Calls.OUTGOING_TYPE->"Outgoing"; Calls.MISSED_TYPE->"Missed"
    Calls.REJECTED_TYPE->"Rejected"; Calls.BLOCKED_TYPE->"Blocked"; Calls.VOICEMAIL_TYPE->"Voicemail"
    Calls.ANSWERED_EXTERNALLY_TYPE->"Answered elsewhere"; else->"Call"
}
class PhoneData(val ctx:Context){
    internal val journal by lazy { CallJournal(ctx.applicationContext) }
    private val cr=ctx.contentResolver
    internal fun relatedNumbers(number: String): List<String> {
        if (number.isBlank() || !ctx.granted(READ_CONTACTS)) return listOf(number)
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val ids = cr.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)?.use { c ->
            buildSet { while (c.moveToNext()) add(c.str(0)) }
        }.orEmpty()
        // A shared number is ambiguous. Keep that number's notes separate from either person's other lines.
        val id = ids.singleOrNull() ?: return listOf(number)
        return cr.query(Phone.CONTENT_URI, arrayOf(Phone.NUMBER), Phone.CONTACT_ID+"=?", arrayOf(id), null)?.use { c ->
            buildSet { add(number); while (c.moveToNext()) add(c.str(0)) }.toList()
        } ?: listOf(number)
    }
    internal fun exportCsv(to: Uri): Int {
        check(ctx.granted(READ_CALL_LOG))
        val calls = history()
        cr.openOutputStream(to, "wt")!!.bufferedWriter().use { journal.writeCsv(it, calls) }
        return calls.size
    }
    val prefs=ctx.getSharedPreferences("phone",Context.MODE_PRIVATE)
    fun lastOutgoing(): String {
        val saved = prefs.getString("lastDial", "").orEmpty()
        if (!ctx.granted(READ_CALL_LOG)) return saved
        val uri = Calls.CONTENT_URI.buildUpon().appendQueryParameter(Calls.LIMIT_PARAM_KEY, "1").build()
        return try {
            cr.query(uri, arrayOf(Calls.NUMBER, Calls.DATE, Calls.NUMBER_PRESENTATION),
                Calls.TYPE + "=?", arrayOf(Calls.OUTGOING_TYPE.toString()), Calls.DATE + " DESC, " + Calls._ID + " DESC")?.use { cursor ->
                if (!cursor.moveToFirst() || cursor.getLong(1) < prefs.getLong("lastDialAt", 0)) saved
                else if (cursor.getInt(2) == TelecomManager.PRESENTATION_ALLOWED) dialString(cursor.str(0)) else ""
            } ?: saved
        } catch (_: SecurityException) { saved }
    }

    fun people():List<PersonRow> {
        if(!ctx.granted(READ_CONTACTS))return emptyList()
        val columns=arrayOf(Phone.CONTACT_ID,Phone.LOOKUP_KEY,Phone.DISPLAY_NAME_PRIMARY,Phone.NUMBER,Phone.TYPE,Phone.LABEL,Phone.PHOTO_THUMBNAIL_URI,Phone.STARRED)
        return buildList { cr.query(Phone.CONTENT_URI,columns,null,null,Phone.SORT_KEY_PRIMARY+" ASC")?.use { c->
            while(c.moveToNext()) add(PersonRow(c.getLong(0),c.str(1),c.str(2),c.str(3),Phone.getTypeLabel(ctx.resources,c.getInt(4),c.str(5)).toString(),c.getString(6),c.getInt(7)!=0))
        } }.distinctBy { it.id to numberKey(it.number) }
    }
    fun favorite(p:PersonRow) {
        val uri=ContactsContract.Contacts.getLookupUri(p.id,p.lookup)
        check(cr.update(uri,ContentValues().apply{put(ContactsContract.Contacts.STARRED,if(p.favorite)0 else 1)},null,null)>0)
    }
    fun history():List<Recent> {
        if(!ctx.granted(READ_CALL_LOG))return emptyList()
        val cols=arrayOf(Calls._ID,Calls.NUMBER,Calls.CACHED_NAME,Calls.TYPE,Calls.DATE,Calls.DURATION,Calls.PHONE_ACCOUNT_ID,Calls.FEATURES,Calls.NUMBER_PRESENTATION)
        return buildList { cr.query(Calls.CONTENT_URI,cols,null,null,Calls.DATE+" DESC")?.use {c->while(c.moveToNext()) add(Recent(
            c.getLong(0),c.str(1),c.str(2),c.getInt(3),c.getLong(4),c.getLong(5),c.str(6),c.getInt(7) and Calls.FEATURES_VIDEO != 0,c.getInt(8))) } }
    }
    fun deleteHistory(ids:List<Long>) = ids.distinct().chunked(200).sumOf { batch ->
        cr.delete(Calls.CONTENT_URI,Calls._ID+" IN ("+batch.joinToString(","){"?"}+")",batch.map(Long::toString).toTypedArray())
    }
    fun blocked():List<Pair<Long,String>> = buildList {
        
        cr.query(BlockedNumberContract.BlockedNumbers.CONTENT_URI,arrayOf(BlockedNumberContract.BlockedNumbers.COLUMN_ID,BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER),null,null,null)?.use {c->while(c.moveToNext())add(c.getLong(0) to c.str(1)) }
    }
    fun block(n:String) {
        val v=numberKey(n);require(v.isNotEmpty() && !ctx.emergency(v))
        cr.insert(BlockedNumberContract.BlockedNumbers.CONTENT_URI, ContentValues().apply { put(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER,n) }) ?: error("Android did not save the number")
    }
    fun unblock(id:Long)=cr.delete(ContentUris.withAppendedId(BlockedNumberContract.BlockedNumbers.CONTENT_URI,id),null,null)
    fun reputation(number:String):Reputation? {
        val row=prefs.getString("id/"+numberKey(number),null) ?: return null
        return runCatching { JSONObject(row).let { Reputation(it.getString("name"), it.getInt("risk")) } }.getOrNull()
    }
    fun report(n:String,name:String,risk:Int) {
        require(numberKey(n).isNotBlank() && risk in 0..2)
        prefs.edit { putString("id/"+numberKey(n),JSONObject().put("name",name.take(120)).put("risk",risk).toString()) }
    }
    fun voicemail():List<MailRow> = buildList {
        cr.query(Voicemails.CONTENT_URI,arrayOf(Voicemails._ID,Voicemails.NUMBER,Voicemails.DATE,Voicemails.DURATION,Voicemails.HAS_CONTENT),null,null,Voicemails.DATE+" DESC")?.use {c->
            while(c.moveToNext())add(MailRow(c.getLong(0),c.str(1),c.getLong(2),c.getLong(3),c.getInt(4)!=0))
        }
    }
    fun exportHistory(to:Uri):Int {
        check(ctx.granted(READ_CALL_LOG))
        val rows=JSONArray()
        val columns=arrayOf(Calls.NUMBER,Calls.NUMBER_PRESENTATION,Calls.TYPE,Calls.DATE,Calls.DURATION,Calls.PHONE_ACCOUNT_ID,Calls.PHONE_ACCOUNT_COMPONENT_NAME,Calls.FEATURES,Calls.CACHED_NAME)
        cr.query(Calls.CONTENT_URI,columns,null,null,Calls.DATE+" ASC")?.use {c->
            while(c.moveToNext())rows.put(JSONObject().apply {columns.forEachIndexed { i,k-> if(!c.isNull(i))put(k,c.str(i)) }})
        } ?: error("Call history unavailable")
        val backup=JSONObject().put("format","PhoneBridgePhone/1").put("calls",rows)
            .put("notes", JSONArray(journal.search().map { it.json() }))
        cr.openOutputStream(to,"wt")!!.bufferedWriter().use {it.write(backup.toString())}
        return rows.length()
    }
    fun restoreHistory(from:Uri):Int {
        check(ctx.granted(READ_CALL_LOG) && ctx.granted(WRITE_CALL_LOG))
        val raw=cr.openInputStream(from)!!.use {it.readNBytes(16*1024*1024+1)}
        require(raw.size<=16*1024*1024)
        val doc=JSONObject(String(raw,Charsets.UTF_8));require(doc.getString("format")=="PhoneBridgePhone/1")
        val rows=doc.getJSONArray("calls"); require(rows.length()<=100000)
        fun key(n:String,date:Long,type:Int,sim:String)=listOf(n,date.toString(),type.toString(),sim)
        val seen=history().map {key(it.number,it.date,it.kind,it.sim)}.toMutableSet()
        val validated=(0 until rows.length()).map { i ->
            val o=rows.getJSONObject(i);val n=o.optString(Calls.NUMBER);val date=o.getLong(Calls.DATE);val kind=o.getInt(Calls.TYPE)
            require(n.length<=128 && date>0 && kind in 1..7 && o.getLong(Calls.DURATION)>=0)
            val pair=key(n,date,kind,o.optString(Calls.PHONE_ACCOUNT_ID))
            pair to ContentValues().apply {
                put(Calls.NUMBER,n);put(Calls.DATE,date);put(Calls.TYPE,kind);put(Calls.DURATION,o.getLong(Calls.DURATION))
                put(Calls.NUMBER_PRESENTATION,o.optInt(Calls.NUMBER_PRESENTATION,1));put(Calls.FEATURES,o.optInt(Calls.FEATURES))
                for(k in listOf(Calls.PHONE_ACCOUNT_ID,Calls.PHONE_ACCOUNT_COMPONENT_NAME,Calls.CACHED_NAME))if(o.has(k))put(k,o.getString(k))
                put(Calls.NEW,0);put(Calls.IS_READ,1)
            }
        }
        val entries = doc.optJSONArray("notes") ?: JSONArray()
        require(entries.length() <= 100000)
        val notes = (0 until entries.length()).map { index ->
            val o = entries.getJSONObject(index)
            JournalNote(o.getString("number"),o.getString("call"),o.getString("name"),o.getString("note"),
                o.getString("tags"),o.getLong("updated")).also(journal::validate)
        }
        var imported=0
        validated.filter { seen.add(it.first) }.chunked(100).forEach { batch ->
            val ops=ArrayList(batch.map {ContentProviderOperation.newInsert(Calls.CONTENT_URI).withValues(it.second).build()})
            cr.applyBatch(android.provider.CallLog.AUTHORITY,ops);imported+=batch.size
        }
        notes.forEach { journal.save(it, overwrite = false) }
        return imported
    }
}
fun Context.emergency(number:String):Boolean = runCatching {
    getSystemService(android.telephony.TelephonyManager::class.java).isEmergencyNumber(number)
}.getOrDefault(false)

fun Context.safeForRemoteNumber(number:String):Boolean {
    if(number.isBlank())return false
    return try { !getSystemService(android.telephony.TelephonyManager::class.java).isEmergencyNumber(number) }
    catch (_:RuntimeException) { false }
}
