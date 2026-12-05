package dev.localworkbench.phone

import androidx.core.database.sqlite.transaction

import androidx.core.content.edit

import android.app.PendingIntent
import android.content.*
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.util.UUID

internal const val MAX_SMS_BODY = 8000
internal const val MAX_ADDRESSES = 20

internal fun smsRecipients(input: String): List<String>? {
    if (input.isBlank() || input.length > 1000) return null
    val addresses = input.split(',', ';', '\n').map { it.trim() }.filter(String::isNotEmpty)
    if (addresses.isEmpty() || addresses.size > MAX_ADDRESSES) return null
    return addresses.map { raw ->
        val n = raw.filterNot { it.isWhitespace() || it in "()-." }
        if (!Regex("""\+?[0-9]{1,20}""").matches(n)) return null
        n
    }.distinct()
}

internal data class SmsDraft(val id: String = UUID.randomUUID().toString(), val recipients: String = "",
                             val body: String = "", val sim: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
    fun json() = JSONObject().put("recipients",recipients).put("body",body).put("sim",sim).toString()
}

internal class SmsNotebook(context: Context, name: String = "sms-drafts") {
    private val prefs = context.getSharedPreferences(name,Context.MODE_PRIVATE)
    fun get(id: String): SmsDraft? = prefs.getString("draft/$id",null)?.let { raw ->
        val data = JSONObject(raw)
        SmsDraft(id,data.getString("recipients"),data.getString("body"),data.optInt("sim",-1))
    }
    fun last() = get(prefs.getString("last","").orEmpty())
    fun list() = prefs.all.keys.filter { it.startsWith("draft/") }.mapNotNull { get(it.removePrefix("draft/")) }
    fun save(draft: SmsDraft) { prefs.edit { putString("draft/" + draft.id, draft.json()); putString("last", draft.id) } }
    fun backup() = JSONObject().put("drafts",org.json.JSONArray(list().map { JSONObject(it.json()).put("id",it.id) }))
        .put("last",prefs.getString("last","").orEmpty())
    fun restore(data:JSONObject) {
        val rows=data.getJSONArray("drafts")
        // A restore must report a failed synchronous commit to the caller. KTX edit returns Unit.
        @android.annotation.SuppressLint("UseKtx")
        val edit=prefs.edit().clear()
        val ids=mutableSetOf<String>()
        for(i in 0 until rows.length()) {
            val row=rows.getJSONObject(i)
            val id=row.getString("id")
            require(UUID.fromString(id).toString()==id && ids.add(id))
            val draft=SmsDraft(id,row.getString("recipients"),row.getString("body"),row.getInt("sim"))
            require(draft.recipients.length<=4096 && draft.body.length<=MAX_SMS_BODY)
            edit.putString("draft/"+id,draft.json())
        }
        val last=data.getString("last")
        if(last in ids)edit.putString("last",last)
        check(edit.commit())
    }
    fun remove(id: String) { prefs.edit { remove("draft/$id") } }
}

internal data class SmsProgress(val total: Int, val sent: Int, val failed: Int, val since: Long) {
    val pending get() = total - sent - failed
    fun label(): String = when {
        total == 0 -> ""
        pending == 0 && failed == 0 -> "Sent · $sent of $total parts"
        pending == 0 -> "$sent sent · $failed failed"
        System.currentTimeMillis() - since > 600000 -> "$sent sent · $failed failed · $pending unconfirmed"
        else -> "$sent sent · $failed failed · $pending awaiting carrier confirmation"
    }
}

internal class SmsLedger(context: Context, name: String = "sms-results.db") : SQLiteOpenHelper(context,name,null,1) {
    val revision = MutableStateFlow(0)
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE parts(draft TEXT NOT NULL, recipient INTEGER NOT NULL, part INTEGER NOT NULL,
            result INTEGER, started INTEGER NOT NULL, PRIMARY KEY(draft,recipient,part))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit
    fun progress(id: String): SmsProgress = readableDatabase.rawQuery("""SELECT COUNT(*),
        SUM(result=-1),SUM(result!=-1),MIN(started) FROM parts WHERE draft=?""",arrayOf(id)).use {
        it.moveToFirst(); SmsProgress(it.getInt(0),it.getInt(1),it.getInt(2),it.getLong(3))
    }
    fun forget(id: String) { writableDatabase.delete("parts","draft=?",arrayOf(id)); revision.update { it+1 } }
    fun result(id: String, recipient: Int, part: Int, result: Int) {
        writableDatabase.execSQL("UPDATE parts SET result=? WHERE draft=? AND recipient=? AND part=? AND result IS NULL",
            arrayOf<Any>(result,id,recipient,part))
        revision.update { it+1 }
    }
    fun submit(draft: SmsDraft, parts: ArrayList<String>, send: (String,Int) -> Unit) {
        val numbers = requireNotNull(smsRecipients(draft.recipients)) { "Check the recipients" }
        require(draft.body.isNotBlank() && draft.body.length <= MAX_SMS_BODY && parts.size in 1..255)
        val db = writableDatabase
        db.transaction {
            check(progress(draft.id).total == 0) { "This message already has a send attempt" }
            val started = System.currentTimeMillis()
            for (i in numbers.indices) for (j in parts.indices)
                db.execSQL("INSERT INTO parts(draft,recipient,part,started) VALUES (?,?,?,?)", arrayOf<Any>(draft.id,i,j,started))
        }
        revision.update { it+1 }
        numbers.forEachIndexed { i, number ->
            try { send(number,i) }
            catch (_: RuntimeException) { for (j in parts.indices) result(draft.id,i,j,SmsManager.RESULT_ERROR_GENERIC_FAILURE) }
        }
    }
}

internal fun smsResultIntent(app: PhoneApp, draft: String, recipient: Int, part: Int): PendingIntent {
    val uri = Uri.Builder().scheme("phonebridge-sms").authority("sent").appendPath(draft)
        .appendPath(recipient.toString()).appendPath(part.toString()).build()
    val intent = Intent(app,SmsSentReceiver::class.java).setData(uri)
    return PendingIntent.getBroadcast(app,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
}

internal fun sendSms(app: PhoneApp, draft: SmsDraft, subscription: Int) {
    require(SubscriptionManager.isValidSubscriptionId(subscription)) { "Choose a sending SIM" }
    check(app.granted(android.Manifest.permission.SEND_SMS)) { "Allow SMS access first" }
    val manager = app.getSystemService(SmsManager::class.java).createForSubscriptionId(subscription)
    val parts = manager.divideMessage(draft.body)
    app.smsLedger.submit(draft,parts) { number, recipient ->
        val callbacks = ArrayList(parts.indices.map { part -> smsResultIntent(app,draft.id,recipient,part) })
        if (parts.size == 1) manager.sendTextMessage(number,null,parts.first(),callbacks.first(),null)
        else manager.sendMultipartTextMessage(number,null,parts,callbacks,null)
    }
}

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        val path = uri.pathSegments
        if (uri.scheme != "phonebridge-sms" || uri.authority != "sent" || path.size != 3) return
        val recipient = path[1].toIntOrNull() ?: return
        val part = path[2].toIntOrNull() ?: return
        (context.applicationContext as PhoneApp).smsLedger.result(path[0],recipient,part,resultCode)
    }
}
