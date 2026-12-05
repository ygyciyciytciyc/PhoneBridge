package dev.localworkbench.phonebridge

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.serialization.Serializable
import java.io.*
import java.security.MessageDigest
import java.util.UUID

/** Public folders use Android's on-device names. A content URI is a user-selected SAF tree. */
object ReceiveFolders {
    val folders=listOf("DCIM","Documents","Download","Pictures","Movies","Music")
    private val photos="jpg jpeg jpe jfif png webp gif bmp heic heif avif tiff tif dng raw cr2 cr3 nef arw rw2 raf".split(" ").toSet()
    private val docs="pdf txt text csv tsv md rtf doc docx docm dot dotx odf odt ods odp odg odb odc odm ott ots otp ppt pptx pptm pps ppsx xls xlsx xslx xlsm xlsb xlt xltx epub pages numbers key".split(" ").toSet()
    private val videos="mp4 m4v mov mkv webm 3gp avi mpg mpeg".split(" ").toSet()
    private val music="mp3 m4a aac flac wav ogg opus aiff mid midi".split(" ").toSet()
    fun ext(s:String)=s.trim().removePrefix(".").lowercase(java.util.Locale.ROOT)
    fun validExt(s:String)=s.matches(Regex("[a-z0-9][a-z0-9_+-]{0,23}"))
    fun folder(name:String,rules:Map<String,String>):String {
        val x=ext(name.substringAfterLast('.',""));return rules[x] ?: when(x){
            in photos->"DCIM";in docs->"Documents";in videos->"Movies";in music->"Music";else->"Download"}
    }
    fun label(s:String)=when {s=="Download"->"Downloads";s.startsWith("content://")->runCatching{DocumentsContract.getTreeDocumentId(Uri.parse(s)).substringAfter(':').ifEmpty{"Selected folder"}}.getOrDefault("Selected folder");else->s}
    fun mime(f:FileMeta):String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext(f.name.substringAfterLast('.',"")))
        ?: f.mime.takeIf { it.matches(Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")) } ?: "application/octet-stream"
}

@Serializable data class FileCursor(val offset:Long=0,val skip:Boolean=false)
fun validateCursors(files:List<FileMeta>,plan:List<FileCursor>):List<FileCursor> {
    require(files.size==plan.size && files.zip(plan).all{(f,c)->c.offset in 0..f.size && (!c.skip || c.offset==f.size)})
    return plan
}
internal fun InputStream.shareDigest(probe:TransferProbe?=null):String {
    val h=MessageDigest.getInstance("SHA-256");val buf=ByteArray(512*1024)
    while(true){val n=readPayload(buf,buf.size,probe);if(n<0)break;h.hashPayload(buf,n,probe)}
    return h.digest().hexShare()
}

/** Private ledger. A pending MediaStore row can only be opened by its owner. No path or URI is accepted from a peer. */
class ShareDownloads(private val ctx:Context,val files:List<FileMeta>, private val peer:String="", private val probe:TransferProbe?=null):AutoCloseable {
    private val resolver=ctx.contentResolver
    private val ledger=ctx.getSharedPreferences("received-files-v2",Context.MODE_PRIVATE)
    private val prefs=(ctx.applicationContext as? SharingApplication)?.prefs?.value ?: Prefs()
    private val rows=arrayOfNulls<Uri>(files.size)
    private val partialKeys=arrayOfNulls<String>(files.size)
    private val hashes=arrayOfNulls<String>(files.size)
    private val targets=arrayOfNulls<Uri>(files.size)
    private var out:ParcelFileDescriptor.AutoCloseOutputStream?=null
    private var hash=MessageDigest.getInstance("SHA-256")
    private var ready=false
    private var planned=false
    private var plan=files.map{FileCursor()}
    var index=0;private set
    var offset=0L;private set
    init {checkManifest(files,prefs.fileLimit)}
    private val hex=Regex("[0-9a-f]{64}")
    private fun doneKey(f:FileMeta,h:String)="received/$h/"+f.size
    private fun uri(key:String)=ledger.getString(key,null)?.let(Uri::parse)
    private fun length(u:Uri)=runCatching{resolver.openFileDescriptor(u,"r")!!.use{it.statSize}}.getOrDefault(-1L)
    private fun done(f:FileMeta,h:String):Uri? {
        if(!prefs.skipIdenticalFiles)return null
        val k=doneKey(f,h);val u=uri(k)
        if(u!=null && length(u)==f.size && runCatching { resolver.openInputStream(u)!!.use { it.shareDigest(probe)==h } }.getOrDefault(false))return u
        if(u!=null)ledger.edit().remove(k).apply()
        // Previous releases received into this one folder. Never scan the user's gallery or other downloads.
        val coll=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return resolver.query(coll,arrayOf("_id"),"relative_path=? AND is_pending=0 AND _size=? AND owner_package_name=?",
            arrayOf("Download/PhoneBridge/",f.size.toString(),ctx.packageName),null)?.use{c->
            while(c.moveToNext()){
                val candidate=android.content.ContentUris.withAppendedId(coll,c.getLong(0))
                val match=runCatching{resolver.openInputStream(candidate)!!.use{it.shareDigest(probe)==h}}.getOrDefault(false)
                if(match){ledger.edit().putString(k,candidate.toString()).apply();return@use candidate}
            };null
        }
    }
    private fun pending(u:Uri):Boolean=runCatching { resolver.query(u,arrayOf(MediaStore.MediaColumns.IS_PENDING),null,null,null)?.use{ it.moveToFirst() && it.getInt(0)==1 }==true }.getOrDefault(false)
    private fun removePending(u:Uri?) { if(u!=null && pending(u)) runCatching{resolver.delete(u,null,null)} }
    /** Called only after peer authentication and transfer approval. Offsets survive process death and new grants. */
    fun prepare():List<FileCursor> {
        check(!planned && index==0);planned=true
        val occurrences=mutableMapOf<String,Int>()
        val peerDigest=digest(peer.toByteArray())
        plan=files.mapIndexed { i,f->
            require(peer.isNotEmpty() && hex.matches(f.hash))
            val d=doneKey(f,f.hash)
            val occurrence=occurrences.getOrDefault(d,0)
            occurrences[d]=occurrence+1
            val repeated=occurrence!=0
            val existing=if(repeated && prefs.skipIdenticalFiles)null else done(f,f.hash)
            if(existing!=null || (prefs.skipIdenticalFiles && repeated)) {
                targets[i]=existing;FileCursor(f.size,true)
            } else {
                val k="partial/"+peerDigest+"/"+f.hash+"/"+f.size+"/"+occurrence
                partialKeys[i]=k
                val u=uri(k)
                val n=if(u!=null && pending(u))length(u) else -1L
                if(u!=null && n in 0..f.size) {rows[i]=u;FileCursor(n)}
                else {if(u!=null){removePending(u);ledger.edit().remove(k).apply()};FileCursor()}
            }
        }
        checkReceiveSpace(prefs.transferPolicy,files.indices.sumOf{files[it].size-plan[it].offset})
        offset=plan.first().offset;return plan
    }
    private fun open():ParcelFileDescriptor.AutoCloseOutputStream {
        out?.let{return it}
        if(!planned)checkReceiveSpace(prefs.transferPolicy,files[index].size-offset)
        var u=rows[index]
        if(u==null){
            u=requireNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),ContentValues().apply{
                put(MediaStore.MediaColumns.DISPLAY_NAME,"PB-"+UUID.randomUUID()+".part");put(MediaStore.MediaColumns.MIME_TYPE,"application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/PhoneBridge/");put(MediaStore.MediaColumns.IS_PENDING,1)
            }));rows[index]=u
            partialKeys[index]?.let{check(ledger.edit().putString(it,u.toString()).commit())}
        }
        if(offset>0)resolver.openInputStream(u)!!.use{input->
            var left=offset;val buf=ByteArray(512*1024)
            while(left>0){val n=input.readPayload(buf,minOf(left,buf.size.toLong()).toInt(),probe);if(n<=0)throw EOFException();hash.hashPayload(buf,n,probe);left-=n}
        }
        return ParcelFileDescriptor.AutoCloseOutputStream(resolver.openFileDescriptor(u,"rw")!!).also{
            try{check(it.channel.size()==offset);it.channel.position(offset);out=it}catch(e:Throwable){it.close();throw e}
        }
    }
    fun write(data:ByteArray,count:Int=data.size) {
        require(index<files.size && !plan[index].skip && count in 0..data.size && count.toLong()<=files[index].size-offset)
        val stream=open()
        if(probe==null)stream.write(data,0,count) else probe.write(stream,data,count)
        hash.hashPayload(data,count,probe);offset+=count
    }
    fun finish(expected:String) {
        require(index<files.size && offset==files[index].size && expected.matches(hex) && (files[index].hash.isEmpty() || files[index].hash==expected))
        if(!plan[index].skip){
            open().use{if(probe==null)it.fd.sync() else probe.sync(it.fd::sync)};out=null
            if(hash.digest().hexShare()!=expected){removePending(rows[index]);partialKeys[index]?.let{ledger.edit().remove(it).apply()};error("File checksum mismatch. Retry to receive a fresh copy.")}
        }
        hashes[index]=expected;hash=MessageDigest.getInstance("SHA-256");index++;offset=plan.getOrNull(index)?.offset ?: 0L
    }
    private fun publish(src:Uri,f:FileMeta):Uri {
        val folder=ReceiveFolders.folder(f.name,prefs.fileRoutes); val mime=ReceiveFolders.mime(f);val name=cleanShareName(f.name)
        if(folder.startsWith("content://")){
            val tree=Uri.parse(folder);val root=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
            val dest=requireNotNull(DocumentsContract.createDocument(resolver,root,mime,name)){"Selected folder is unavailable"}
            try{resolver.openInputStream(src)!!.use{i->resolver.openOutputStream(dest,"w")!!.use{o->i.copyTo(o,512*1024)}}}
            catch(e:Throwable){runCatching{DocumentsContract.deleteDocument(resolver,dest)};throw e}
            return dest
        }
        require(folder in ReceiveFolders.folders)
        val v=MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection=when {
            mime.startsWith("image/") && folder in setOf("DCIM","Pictures")->MediaStore.Images.Media.getContentUri(v)
            mime.startsWith("video/") && folder in setOf("DCIM","Movies","Pictures")->MediaStore.Video.Media.getContentUri(v)
            mime.startsWith("audio/") && folder=="Music"->MediaStore.Audio.Media.getContentUri(v)
            else->MediaStore.Files.getContentUri(v)
        }
        val values=ContentValues().apply{put(MediaStore.MediaColumns.DISPLAY_NAME,name);put(MediaStore.MediaColumns.MIME_TYPE,mime);put(MediaStore.MediaColumns.RELATIVE_PATH,"$folder/")}
        // The Downloads URI limits moves to Download/. Address the same owned row in the Files collection.
        val generic=android.content.ContentUris.withAppendedId(MediaStore.Files.getContentUri(v),android.content.ContentUris.parseId(src))
        val moved=runCatching{resolver.update(generic,ContentValues(values).apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)==1}.getOrDefault(false)
        if(moved)return generic
        val dest=requireNotNull(resolver.insert(collection,ContentValues(values).apply{put(MediaStore.MediaColumns.IS_PENDING,1)})){"Cannot save in "+ReceiveFolders.label(folder)}
        try{resolver.openInputStream(src)!!.use{i->resolver.openOutputStream(dest,"w")!!.use{o->i.copyTo(o,512*1024)}}
            check(resolver.update(dest,ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)==1)
        }catch(e:Throwable){resolver.delete(dest,null,null);throw e}
        return dest
    }
    fun commit(){
        require(index==files.size && !ready)
        val committed=mutableMapOf<String,Uri>()
        files.forEachIndexed{i,f->
            val h=hashes[i]!!;val k=doneKey(f,h);val src=rows[i]
            val previous=targets[i] ?: if(prefs.skipIdenticalFiles)committed[k] ?: (if(!planned)done(f,h) else null) else null
            val result=previous ?: publish(requireNotNull(src),f)
            val edit=ledger.edit().putString(k,result.toString());partialKeys[i]?.let{edit.remove(it)};check(edit.commit())
            targets[i]=result;committed[k]=result;removePending(src)
        };ready=true
    }
    override fun close(){runCatching{out?.close()};out=null
        rows.forEachIndexed{i,u->if(partialKeys[i]==null)removePending(u)}
    }
}
