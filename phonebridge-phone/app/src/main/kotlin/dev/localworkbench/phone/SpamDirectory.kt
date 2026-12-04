package dev.localworkbench.phone

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.nio.ByteBuffer

internal const val MAX_LIST_BYTES = 8 * 1024 * 1024
internal const val MAX_LIST_ROWS = 100_000

internal data class SpamSource(val name: String, val count: Int)
internal class SpamDirectory(context: Context, dbName: String = "caller_directory.db") :
    SQLiteOpenHelper(context, dbName, null, 1) {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sources(name TEXT PRIMARY KEY, count INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE entries(number TEXT NOT NULL, source TEXT NOT NULL, label TEXT NOT NULL, risk INTEGER NOT NULL, PRIMARY KEY(number,source))")
        db.execSQL("CREATE INDEX entries_by_source ON entries(source)")
        db.execSQL("CREATE TABLE rules(kind TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(kind,value))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown caller directory version")

    fun sources(): List<SpamSource> = readableDatabase.rawQuery("SELECT name,count FROM sources ORDER BY name", null).use { c ->
        buildList { while (c.moveToNext()) add(SpamSource(c.getString(0), c.getInt(1))) }
    }
    fun rules(): List<SpamRule> = readableDatabase.rawQuery("SELECT kind,value FROM rules ORDER BY kind,value", null).use { c ->
        buildList { while (c.moveToNext()) add(SpamRule(c.getString(0), c.getString(1))) }
    }

    private fun write(block: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try { block(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun rule(kind: String, value: String, add: Boolean) = write { db ->
        val args = arrayOf(kind, value)
        if (add) {
            db.execSQL("INSERT OR IGNORE INTO rules VALUES(?,?)", args)
            require(android.database.DatabaseUtils.queryNumEntries(db, "rules") <= 512) { "The phone supports 512 personal rules" }
        } else db.delete("rules", "kind=? AND value=?", args)
    }

    fun lookup(number: String): Pair<Reputation?, Int> =
        readableDatabase.rawQuery("SELECT label,risk,source FROM entries WHERE number=? ORDER BY risk DESC,source", arrayOf(number)).use { c ->
            if (!c.moveToFirst()) return@use null to 0
            val strongest = Reputation(c.getString(0), c.getInt(1), c.getString(2))
            var reports = 0
            do { if (c.getInt(1) > 0) reports++ } while (c.moveToNext())
            strongest to reports
        }

    fun remove(name: String) = write { db ->
        db.delete("entries", "source=?", arrayOf(name))
        db.delete("sources", "name=?", arrayOf(name))
    }

    fun replace(name: String, stream: InputStream, canonical: (String) -> String, active: () -> Boolean = { true }): Int {
        require(name.isNotBlank() && name.length <= 96 && name.none(Char::isISOControl)) { "Invalid list name" }
        val raw = stream.readNBytes(MAX_LIST_BYTES + 1)
        require(raw.size <= MAX_LIST_BYTES) { "List exceeds 8 MiB" }
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString().removePrefix("\uFEFF").trim()
        val entries = parseDirectory(text, canonical)
        write { db ->
            db.delete("entries", "source=?", arrayOf(name))
            db.compileStatement("INSERT INTO entries VALUES(?,?,?,?)").use { insert ->
                insert.bindString(2, name)
                entries.forEach { (number, rep) ->
                    insert.bindString(1, number); insert.bindString(3, rep.label); insert.bindLong(4, rep.level.toLong())
                    insert.executeInsert()
                }
            }
            db.execSQL("INSERT OR REPLACE INTO sources VALUES(?,?)", arrayOf<Any>(name, entries.size))
            require(android.database.DatabaseUtils.queryNumEntries(db, "sources") <= 64) { "The phone supports 64 community lists" }
            check(active()) { "Import session expired" }
        }
        return entries.size
    }
}

private fun csvRow(line: String): List<String> {
    val fields = mutableListOf<String>()
    var index = 0
    while (true) {
        val cell = StringBuilder()
        if (line.getOrNull(index) == '"') {
            index++
            while (true) {
                val ch = line.getOrNull(index++) ?: error("Unclosed CSV quote")
                if (ch != '"') cell.append(ch)
                else if (line.getOrNull(index) == '"') { cell.append('"'); index++ } else break
            }
        } else while (index < line.length && line[index] != ',') cell.append(line[index++])
        fields += cell.toString().trim()
        if (index == line.length) break
        require(line[index++] == ',' && fields.size < 3) { "Expected number, name, risk" }
    }
    return fields
}

internal fun parseDirectory(text: String, canonical: (String) -> String): Map<String, Reputation> {
    val entries = LinkedHashMap<String, Reputation>()
    var count = 0
    fun add(raw: String, label: String, risk: Int) {
        require(++count <= MAX_LIST_ROWS) { "List exceeds 100,000 rows" }
        require(risk in 0..2) { "Invalid risk on entry $count" }
        val number = canonical(cleanPattern(raw, "block"))
        val rep = Reputation(label.trim().take(120).ifBlank { if (risk == 0) "Business" else "Community report" }, risk)
        if (risk >= (entries[number]?.level ?: -1)) entries[number] = rep
    }
    if (text.startsWith("[")) {
        val rows = JSONArray(text)
        require(rows.length() <= MAX_LIST_ROWS) { "List exceeds 100,000 rows" }
        for (i in 0 until rows.length()) when (val row = rows.get(i)) {
            is String -> add(row, "", 1)
            is JSONObject -> add(row.getString("number"), row.optString("name"), row.opt("risk")?.toString()?.toInt() ?: 1)
            else -> error("Invalid entry ${i+1}")
        }
    } else {
        var first = true
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
            val cells = csvRow(trimmed)
            if (first && cells.map { it.lowercase() } in listOf(listOf("number"),listOf("number","name"),listOf("number","name","risk"))) { first = false; continue }
            first = false
            add(cells[0], cells.getOrNull(1).orEmpty(), cells.getOrNull(2)?.toInt() ?: 1)
        }
    }
    require(entries.isNotEmpty()) { "The list contains no numbers" }
    return entries
}
