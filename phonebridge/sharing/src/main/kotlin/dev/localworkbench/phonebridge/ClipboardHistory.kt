package dev.localworkbench.phonebridge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.UUID

data class ClipRow(val id:String,val title:String,val format:String,val pinned:Boolean,val expires:Long)

class ClipboardHistory(context:Context, name:String="clipboard-history.sqlite",private val clock:()->Long=System::currentTimeMillis) : SQLiteOpenHelper(context,
    File(context.noBackupFilesDir,name).absolutePath,null,1) {
    val revision=MutableStateFlow(0L)
    override fun onConfigure(db:SQLiteDatabase){db.rawQuery("PRAGMA secure_delete=ON",null).use{it.moveToFirst()}}
    override fun onCreate(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE clips(id TEXT PRIMARY KEY, digest TEXT NOT NULL UNIQUE, title TEXT NOT NULL, format TEXT NOT NULL, content TEXT NOT NULL, bytes INTEGER NOT NULL, created INTEGER NOT NULL, expires INTEGER NOT NULL, pinned INTEGER NOT NULL DEFAULT 0)")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=Unit
    private fun purge(db:SQLiteDatabase,now:Long) = db.delete("clips","expires>0 AND expires<=?",arrayOf(now.toString()))
    @Synchronized fun prune() { if(purge(writableDatabase,clock())>0)revision.value++ }
    @Synchronized fun remember(content:ClipboardContent,minutes:Int):String? {
        require(content.valid() && minutes in 0..525600)
        val json=wire.encodeToString(content);val hash=digest(json.toByteArray());val db=writableDatabase;val now=clock()
        db.beginTransaction()
        val id=try {
            purge(db,now)
            val existing=db.rawQuery("SELECT id FROM clips WHERE digest=?",arrayOf(hash)).use{if(it.moveToFirst())it.getString(0) else null}
            val key=existing ?: UUID.randomUUID().toString()
            if(existing!=null)db.execSQL("UPDATE clips SET created=? WHERE id=?",arrayOf<Any>(now,key))
            else {
                val values=ContentValues().apply {
                    put("id",key);put("digest",hash);put("title",content.label.take(24576));put("format",content.format);put("content",json)
                    put("bytes",json.toByteArray().size);put("created",now);put("expires",if(minutes==0)0L else now+minutes*60000L)
                }
                db.insertOrThrow("clips",null,values)
                val budget=db.rawQuery("SELECT count(*),sum(bytes) FROM clips",null).use{it.moveToFirst();it.getInt(0) to it.getLong(1)}
                var count=budget.first;var size=budget.second
                db.rawQuery("SELECT id,bytes FROM clips WHERE pinned=0 AND id<>? ORDER BY created,rowid",arrayOf(key)).use{cur->
                    while((count>80 || size>32L*1024*1024) && cur.moveToNext()){
                        db.delete("clips","id=?",arrayOf(cur.getString(0)));count--;size-=cur.getLong(1)
                    }
                }
                if(count>80 || size>32L*1024*1024)return null
            }
            db.setTransactionSuccessful();key
        } finally {db.endTransaction()}
        revision.value++;return id
    }
    @Synchronized fun list(query:String=""):List<ClipRow>{
        prune()
        return readableDatabase.rawQuery("SELECT id,title,format,pinned,expires FROM clips WHERE instr(lower(title||' '||format),lower(?))>0 ORDER BY pinned DESC,created DESC,rowid DESC",arrayOf(query.take(256))).use{c->
            buildList { while(c.moveToNext())add(ClipRow(c.getString(0),c.getString(1).take(160),c.getString(2),c.getInt(3)!=0,c.getLong(4))) }
        }
    }
    @Synchronized fun contains(id:String):Boolean {
        prune()
        return readableDatabase.rawQuery("SELECT 1 FROM clips WHERE id=?",arrayOf(id)).use{it.moveToFirst()}
    }
    @Synchronized fun get(id:String):ClipboardContent? {
        prune()
        val db=readableDatabase
        val size=db.rawQuery("SELECT bytes FROM clips WHERE id=?",arrayOf(id)).use{if(it.moveToFirst())it.getInt(0) else return null}
        if(size !in 1..ClipboardContent.MAX_WIRE)return null
        // A single base64-encoded attachment can exceed Android's SQLite CursorWindow.
        val output=java.io.ByteArrayOutputStream(size)
        while(output.size()<size){
            val part=db.rawQuery("SELECT substr(CAST(content AS BLOB),?,262144) FROM clips WHERE id=?",
                arrayOf((output.size()+1).toString(),id)).use{if(it.moveToFirst())it.getBlob(0) else return null}
            if(part.isEmpty())return null
            output.write(part)
        }
        return wire.decodeFromString<ClipboardContent>(output.toString(Charsets.UTF_8.name()))
    }
    @Synchronized fun pinnedBackup():JsonArray {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val rows=list().filter { it.pinned }.map { row->
                obj("content" to wire.encodeToJsonElement(requireNotNull(get(row.id))), "expires" to row.expires)
            }
            db.setTransactionSuccessful()
            return JsonArray(rows)
        } finally {db.endTransaction()}
    }

    @Synchronized fun restorePinned(rows:JsonArray) {
        require(rows.size<=80)
        val db=writableDatabase
        db.beginTransaction()
        try {
            purge(db,clock())
            val preserved=db.rawQuery("SELECT id FROM clips WHERE pinned=0",null).use { c->
                buildList {while(c.moveToNext())add(c.getString(0))}
            }
            db.delete("clips","pinned=1",null)
            var bytes=0L
            for(row in rows.asReversed()) {
                val item=row.jsonObject
                val expires=item.getValue("expires").jsonPrimitive.long
                require(expires>=0)
                if(expires!=0L && expires<=clock())continue
                val content=wire.decodeFromJsonElement<ClipboardContent>(item.getValue("content"))
                require(content.valid())
                val id=requireNotNull(remember(content,0)){"Not enough clipboard history capacity"}
                bytes+=wire.encodeToString(content).toByteArray().size
                require(bytes<=32L*1024*1024)
                db.execSQL("UPDATE clips SET pinned=1, expires=? WHERE id=?",arrayOf<Any>(expires,id))
            }
            require(preserved.all { id->db.rawQuery("SELECT 1 FROM clips WHERE id=?",arrayOf(id)).use{it.moveToFirst()} }) {
                "Restoring these pins would exceed the clipboard history capacity"
            }
            db.setTransactionSuccessful()
        } finally {db.endTransaction()}
        revision.value++
    }
    @Synchronized fun edit(id:String,pin:Boolean?=null,minutes:Int?=null) {
        require(minutes==null || minutes in 0..525600);prune()
        val values=ContentValues().apply{pin?.let{put("pinned",it)};minutes?.let{put("expires",if(it==0)0L else clock()+it*60000L)}}
        if(values.size()==0)writableDatabase.delete("clips","id=?",arrayOf(id)) else writableDatabase.update("clips",values,"id=?",arrayOf(id))
        revision.value++
    }
}
