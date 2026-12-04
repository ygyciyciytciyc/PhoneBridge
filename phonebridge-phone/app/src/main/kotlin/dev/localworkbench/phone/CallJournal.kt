package dev.localworkbench.phone

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.CallLog.Calls
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.Writer
import java.util.Locale

internal data class JournalNote(val number: String, val callKey: String, val name: String, val body: String,
                                val tags: String, val updated: Long) {
    fun json() = JSONObject().put("number", number).put("call", callKey).put("name", name)
        .put("note", body).put("tags", tags).put("updated", updated)
}

internal class CallJournal(private val context: Context, dbName: String = "call-journal.db") :
    SQLiteOpenHelper(context, dbName, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE notes(number TEXT NOT NULL, call_key TEXT NOT NULL, name TEXT NOT NULL,
            body TEXT NOT NULL, tags TEXT NOT NULL, searchable TEXT NOT NULL, updated INTEGER NOT NULL, PRIMARY KEY(number,call_key))""")
        db.execSQL("CREATE TABLE handled(call_key TEXT PRIMARY KEY)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    private val country by lazy {
        runCatching { context.getSystemService(TelephonyManager::class.java).networkCountryIso }.getOrNull()
            .orEmpty().ifBlank { Locale.getDefault().country }.uppercase(Locale.ROOT)
    }
    fun numberKeyFor(raw: String): String {
        if (raw.any { !it.isDigit() && !it.isWhitespace() && it !in "+().-/" }) return ""
        val n = numberKey(raw)
        if (!Regex("""\+?[0-9]{1,20}""").matches(n)) return ""
        return PhoneNumberUtils.formatNumberToE164(n, country) ?: n
    }
    fun callKey(call: Recent): String {
        val number = if (call.presentation == TelecomManager.PRESENTATION_ALLOWED) numberKeyFor(call.number) else ""
        // A provider assigns new row IDs when the user restores a call-history backup.
        return JSONArray(listOf(number, call.date, call.kind, call.sim, call.presentation)).toString()
    }
    fun search(term: String = "", numbers: List<String> = emptyList()): List<JournalNote> {
        val filters = mutableListOf<String>()
        val args = mutableListOf<String>()
        // instr treats literal wildcard characters in the user's text as ordinary text.
        if (term.isNotBlank()) {
            filters += "instr(searchable,?)>0"
            args += term.trim().lowercase(Locale.ROOT)
        }
        if (numbers.isNotEmpty()) {
            val keys = numbers.map(::numberKeyFor).distinct()
            filters += "number IN (" + keys.joinToString(",") { "?" } + ")"
            args.addAll(keys)
        }
        val where = filters.joinToString(" AND ").ifBlank { null }
        return readableDatabase.query("notes", arrayOf("number","call_key","name","body","tags","updated"),
            where, args.toTypedArray(), null, null, "updated DESC, number, call_key").use { cursor ->
            buildList { while (cursor.moveToNext()) add(JournalNote(cursor.str(0), cursor.str(1), cursor.str(2),
                cursor.str(3), cursor.str(4), cursor.getLong(5))) }
        }
    }
    fun incoming(numbers: List<String>): String {
        if (numbers.none { it.isNotBlank() }) return ""
        val rows = search(numbers = numbers)
        return (rows.firstOrNull { it.callKey.isEmpty() && it.body.isNotBlank() }
            ?: rows.firstOrNull { it.body.isNotBlank() })?.body.orEmpty()
    }
    fun validate(note: JournalNote) {
        val key = numberKeyFor(note.number)
        require(key.isNotEmpty() && note.body.length <= 8000 && note.tags.length <= 512 &&
            note.name.length <= 256 && note.callKey.length <= 512 && note.updated >= 0) { "Invalid journal entry" }
        if (note.callKey.isNotEmpty()) {
            val ref = JSONArray(note.callKey)
            require(ref.length() == 5 && ref.getString(0) == key && ref.getLong(1) > 0 &&
                ref.getInt(2) in 1..7 && ref.getInt(4) == TelecomManager.PRESENTATION_ALLOWED) { "Invalid call reference" }
        }
    }
    fun save(note: JournalNote, overwrite: Boolean = true) {
        validate(note)
        val key = numberKeyFor(note.number)
        val tags = note.tags.split(',').map(String::trim).filter(String::isNotEmpty).distinct().joinToString(", ")
        if (note.body.isBlank() && tags.isEmpty()) {
            if (overwrite) writableDatabase.delete("notes", "number=? AND call_key=?", arrayOf(key,note.callKey))
            return
        }
        val values = ContentValues().apply {
            put("number",key); put("call_key",note.callKey); put("name",note.name); put("body",note.body.trim())
            put("searchable",listOf(note.name,key,note.body,tags).joinToString(" ").lowercase(Locale.ROOT))
            put("tags",tags); put("updated",note.updated)
        }
        writableDatabase.insertWithOnConflict("notes", null, values,
            if (overwrite) SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_IGNORE)
    }
    fun edit(note: JournalNote, expected: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = db.rawQuery("SELECT updated FROM notes WHERE number=? AND call_key=?",
                arrayOf(numberKeyFor(note.number),note.callKey)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            check(current == expected) { "This note changed. Reopen it to see the latest version." }
            save(note.copy(updated=maxOf(System.currentTimeMillis(),current+1)))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun markHandled(calls: List<Recent>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (call in calls.filter { it.kind == Calls.MISSED_TYPE }) {
                db.execSQL("INSERT OR IGNORE INTO handled VALUES (?)", arrayOf(callKey(call)))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun missed(calls: List<Recent>): List<List<Recent>> {
        val done = readableDatabase.rawQuery("SELECT call_key FROM handled", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.str(0)) }
        }
        return calls.filter { it.kind == Calls.MISSED_TYPE && callKey(it) !in done }
            .groupBy { if (it.presentation == TelecomManager.PRESENTATION_ALLOWED && it.number.isNotBlank())
                numberKeyFor(it.number).ifEmpty { callKey(it) } else callKey(it) }.values.toList()
    }
    fun writeCsv(writer: Writer, calls: List<Recent>) {
        fun row(vararg fields: Any) {
            writer.write(fields.joinToString(",") {
                var s = it.toString()
                // Prevent spreadsheet formula evaluation when opening a phone number or caller-supplied text.
                if (s.trimStart().firstOrNull() in listOf('=', '+', '-', '@') || s.startsWith('\t') || s.startsWith('\r')) s = "'$s"
                "\"" + s.replace("\"", "\"\"") + "\""
            })
            writer.write("\r\n")
        }
        row("record","number","name","call_time_ms","direction","duration_seconds","note","tags")
        val notes = search().associateBy { it.number to it.callKey }.toMutableMap()
        for (call in calls) {
            val visible = call.presentation == TelecomManager.PRESENTATION_ALLOWED
            val n = if (visible) call.number else ""
            val note = notes.remove(numberKeyFor(n) to callKey(call))
            row("call",n,if (visible) call.name else "",call.date,kindLabel(call.kind),call.duration,note?.body.orEmpty(),note?.tags.orEmpty())
        }
        for (note in notes.values) {
            val stamp = if (note.callKey.isEmpty()) "" else runCatching { JSONArray(note.callKey).getLong(1).toString() }.getOrDefault("")
            row(if (note.callKey.isEmpty()) "contact" else "call-note",note.number,note.name,stamp,"","",note.body,note.tags)
        }
    }
}
