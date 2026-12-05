package dev.localworkbench.phonebridge

import android.content.*
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.Process
import android.provider.OpenableColumns
import android.text.Html
import android.text.Spanned
import java.io.FileNotFoundException
import java.util.Base64
import java.util.Locale

internal const val ENTRY_TAG="dev.localworkbench.phonebridge.CLIP_ENTRY"

internal class AndroidClipboard(private val app:SharingApplication):ClipboardPort {
    private val manager=app.getSystemService(ClipboardManager::class.java)
    private var listener:ClipboardManager.OnPrimaryClipChangedListener?=null
    override fun read(manual:Boolean):ClipboardContent? {
        if(manager.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)==true)return null
        val clip=manager.primaryClip ?: return null
        if(clip.itemCount !in 1..8 || clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)==true)return null
        val first=clip.getItemAt(0)
        if(clip.itemCount==1 && first.uri==null){
            val value=first.text ?:return null
            val html=first.htmlText ?: if(value is Spanned)Html.toHtml(value,Html.TO_HTML_PARAGRAPH_LINES_INDIVIDUAL) else ""
            return ClipboardContent(value.toString(),html).takeIf{it.valid()}
        }
        var remaining=ClipboardContent.MAX_BYTES
        val list=ArrayList<ClipboardFile>()
        for(i in 0 until clip.itemCount) {
            val uri=clip.getItemAt(i).uri ?:return null
            if(uri.scheme!=ContentResolver.SCHEME_CONTENT)return null
            val own=uri.authority==app.packageName+".clipboard"
            if(!own && app.checkUriPermission(uri,Process.myPid(),Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)!=PackageManager.PERMISSION_GRANTED)return null
            val resolver=app.contentResolver
            val mime=resolver.getType(uri)?.lowercase(Locale.ROOT) ?: "application/octet-stream"
            val info=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)?.use { c->
                if(!c.moveToFirst())null else c.getString(0) to if(c.isNull(1))null else c.getLong(1)
            }
            if(info?.second?.let{it>remaining}==true)return null
            val name=info?.first?.takeIf(ClipboardContent::safeName) ?: "Clipboard-${i+1}"
            val data=resolver.openInputStream(uri)?.use{it.readNBytes(remaining+1)} ?:return null
            if(data.size>remaining)return null
            remaining-=data.size;list.add(ClipboardFile(name,mime,Base64.getEncoder().encodeToString(data)))
        }
        val image=list.size==1 && list[0].mime in ClipboardContent.imageTypes &&
            clip.description.hasMimeType("image/*")
        return ClipboardContent(files=list,image=image).takeIf{it.valid()}
    }
    override fun write(content:ClipboardContent,id:String):Boolean {
        val clip=if(content.files.isEmpty()){
            if(content.html.isEmpty())ClipData.newPlainText("PhoneBridge",content.text)
            else {
                val styled=Html.fromHtml(content.html,Html.FROM_HTML_MODE_COMPACT)
                ClipData.newHtmlText("PhoneBridge",styled.takeIf{it.toString()==content.text} ?:content.text,content.html)
            }
        }else{
            fun item(i:Int)=ClipData.Item(Uri.Builder().scheme("content").authority(app.packageName+".clipboard").appendPath(id).appendPath(i.toString()).build())
            val types=if(content.image)arrayOf(content.files[0].mime) else arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST)
            ClipData("PhoneBridge",types,item(0)).apply {for(i in 1 until content.files.size)addItem(item(i))}
        }
        clip.description.extras=PersistableBundle().apply{putString(ENTRY_TAG,id)}
        manager.setPrimaryClip(clip);return true
    }
    override fun ownedId()=manager.primaryClipDescription?.extras?.getString(ENTRY_TAG)
    override fun clearOwned(id:String){if(ownedId()==id)manager.clearPrimaryClip()}
    override fun watch(change:(()->Unit)?) {
        listener?.let(manager::removePrimaryClipChangedListener)
        listener=change?.let { ClipboardManager.OnPrimaryClipChangedListener(it) }
        listener?.let(manager::addPrimaryClipChangedListener)
    }
}

/** A clipboard URI grants read access to exactly one bounded attachment for the entry's lifetime. */
class ClipboardProvider:ContentProvider(){
    override fun onCreate()=true
    private fun attachment(uri:Uri):ClipboardFile {
        val ctx=requireNotNull(context)
        if(uri.authority!=ctx.packageName+".clipboard" || uri.pathSegments.size!=2)throw FileNotFoundException()
        val id=uri.pathSegments[0];val index=uri.pathSegments[1].toIntOrNull()
        if(!PersonalLimits.id(id) || index==null || index !in 0..7)throw FileNotFoundException()
        // Provider entry points run on Binder threads. Skip caller identity for our private database.
        val token=Binder.clearCallingIdentity()
        return try {(ctx.applicationContext as SharingApplication).clipboardHistory.get(id)?.files?.getOrNull(index) ?:throw FileNotFoundException()}
        finally{Binder.restoreCallingIdentity(token)}
    }
    override fun getType(uri:Uri)=runCatching{attachment(uri).mime}.getOrNull()
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor {
        val file=attachment(uri);val cols=projection ?:arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
        return MatrixCursor(cols).apply{addRow(cols.map{when(it){OpenableColumns.DISPLAY_NAME->file.name;OpenableColumns.SIZE->Base64.getDecoder().decode(file.data).size;else->null}})}
    }
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
        if(mode!="r")throw FileNotFoundException()
        val f=attachment(uri)
        return openPipeHelper(uri,f.mime,null,f){ fd,_,_,_,file->
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(fd).use{it.write(Base64.getDecoder().decode(file!!.data))} }
        }
    }
    override fun insert(uri:Uri,values:ContentValues?):Uri?=throw UnsupportedOperationException()
    override fun update(uri:Uri,values:ContentValues?,selection:String?,args:Array<out String>?):Int=throw UnsupportedOperationException()
    override fun delete(uri:Uri,selection:String?,args:Array<out String>?):Int=throw UnsupportedOperationException()
}
