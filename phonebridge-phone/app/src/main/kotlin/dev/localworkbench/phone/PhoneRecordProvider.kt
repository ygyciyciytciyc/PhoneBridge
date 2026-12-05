package dev.localworkbench.phone

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject

/** Only applications signed with the PhoneBridge key can transfer these user-managed records. */
class PhoneRecordProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method:String, arg:String?, extras:Bundle?):Bundle {
        val app = requireNotNull(context).applicationContext as PhoneApp
        app.enforceCallingOrSelfPermission("dev.localworkbench.phone.permission.LOCAL_CALLS", "PhoneBridge signature required")
        val kind = requireNotNull(arg)
        val fd = requireNotNull(extras?.getParcelable("file", ParcelFileDescriptor::class.java))
        fd.use {
            when (method) {
                "export" -> ParcelFileDescriptor.AutoCloseOutputStream(it).use { out ->
                    val bytes = JSONObject().put("format",1).put("kind",kind).put("data",export(app,kind)).toString().toByteArray()
                    require(bytes.size <= LIMIT)
                    out.write(bytes)
                }
                "import" -> ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
                    val bytes = input.readNBytes(LIMIT + 1)
                    require(bytes.size <= LIMIT)
                    val value = JSONObject(bytes.toString(Charsets.UTF_8))
                    require(value.getInt("format") == 1 && value.getString("kind") == kind)
                    restore(app,kind,value.getJSONObject("data"))
                }
                else -> error("Unknown record operation")
            }
        }
        return Bundle().apply { putBoolean("ok",true) }
    }

    private fun export(app:PhoneApp, kind:String):JSONObject = when(kind) {
        "sms-drafts" -> SmsNotebook(app).backup()
        "journal" -> {
            val journal = app.book.journal
            transaction(journal.readableDatabase) { db ->
                val handled = JSONArray()
                db.rawQuery("SELECT call_key FROM handled ORDER BY call_key",null).use { c ->
                    while(c.moveToNext()) handled.put(c.getString(0))
                }
                JSONObject().put("notes",JSONArray(journal.search().map { it.json() })).put("handled",handled)
            }
        }
        "screening-rules" -> JSONObject().put("rules",JSONArray(app.spam.directory.rules().map {
            JSONObject().put("kind",it.kind).put("value",it.value)
        }))
        "speed-dial" -> JSONObject().apply {
            for (key in 2..9) app.book.prefs.getString("speed/$key",null)?.let { put(key.toString(),it) }
        }
        else -> error("Unknown record collection")
    }

    private fun restore(app:PhoneApp, kind:String, data:JSONObject) {
        when(kind) {
            "sms-drafts" -> SmsNotebook(app).restore(data)
            "journal" -> transaction(app.book.journal.writableDatabase) { db ->
                val journal=app.book.journal
                val notes=data.getJSONArray("notes")
                val handled=data.getJSONArray("handled")
                db.delete("notes",null,null)
                db.delete("handled",null,null)
                for (i in 0 until notes.length()) {
                    val n=notes.getJSONObject(i)
                    journal.save(JournalNote(n.getString("number"),n.getString("call"),n.getString("name"),
                        n.getString("note"),n.getString("tags"),n.getLong("updated")))
                }
                for (i in 0 until handled.length()) {
                    val key=handled.getString(i)
                    require(key.length <= 512 && JSONArray(key).length()==5)
                    db.execSQL("INSERT INTO handled VALUES (?)",arrayOf(key))
                }
            }
            "screening-rules" -> {
                val rules=data.getJSONArray("rules")
                require(rules.length() <= 512)
                transaction(app.spam.directory.writableDatabase) { db ->
                    db.delete("rules",null,null)
                    for(i in 0 until rules.length()) {
                        val r=rules.getJSONObject(i)
                        app.spam.changeRule(r.getString("kind"),r.getString("value"),true)
                    }
                }
                app.spam.revision.value++
            }
            "speed-dial" -> {
                require(data.keys().asSequence().all { it in (2..9).map(Int::toString) })
                val prefs=app.book.prefs.edit()
                for(key in 2..9) {
                    if(!data.has(key.toString())) prefs.remove("speed/$key")
                    else {
                        val number=data.getString(key.toString())
                        require(number.length<=128 && dialString(number)==number)
                        prefs.putString("speed/$key",number)
                    }
                }
                check(prefs.commit())
            }
            else -> error("Unknown record collection")
        }
    }

    private inline fun <T> transaction(db:SQLiteDatabase, block:(SQLiteDatabase)->T):T {
        db.beginTransactionNonExclusive()
        try { val result=block(db); db.setTransactionSuccessful(); return result } finally { db.endTransaction() }
    }

    override fun getType(uri:Uri):String? = null
    override fun query(uri:Uri, projection:Array<out String>?, selection:String?, selectionArgs:Array<out String>?, sortOrder:String?):Cursor? = null
    override fun insert(uri:Uri, values:ContentValues?):Uri? = throw UnsupportedOperationException()
    override fun update(uri:Uri, values:ContentValues?, selection:String?, selectionArgs:Array<out String>?):Int = throw UnsupportedOperationException()
    override fun delete(uri:Uri, selection:String?, selectionArgs:Array<out String>?):Int = throw UnsupportedOperationException()
    private companion object { const val LIMIT=32*1024*1024 }
}
