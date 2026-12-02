package dev.localworkbench.phone

import android.Manifest.permission.*
import android.media.MediaRecorder
import android.net.Uri
import android.os.SystemClock
import java.io.File
import java.util.UUID
import org.json.JSONObject

data class Clip(val id:String,val name:String,val number:String,val at:Long,val file:File)
class Recordings(private val app:PhoneApp){
    val dir get()=File(app.filesDir,"recordings").apply{mkdirs()}
    val available get()=app.granted("android.permission.CAPTURE_AUDIO_OUTPUT") && app.granted(RECORD_AUDIO)
    private var recorder:MediaRecorder?=null
    private var partial:File?=null
    private var info:JSONObject?=null
    var callId:String?=null;private set
    fun automatic(e:Entry){
        if(!available || callId!=null || e.emergency(app))return
        val prefs=app.book.prefs
        val mode=prefs.getString("recordMode","Manual")
        val key=numberKey(e.number)
        if(mode=="All calls" || (mode=="Unsaved numbers" && app.granted(READ_CONTACTS) && e.details.contactDisplayName.isNullOrBlank()) ||
            (mode=="Selected numbers" && key.isNotEmpty() && key in prefs.getString("recordNumbers","").orEmpty().lines().map(::numberKey)))start(e)
    }
    fun start(e:Entry):Boolean {
        if(!available || callId!=null || e.emergency(app) || e.state!=android.telecom.Call.STATE_ACTIVE)return false
        val id=UUID.randomUUID().toString();val tmp=File(dir,"$id.partial")
        val rec=MediaRecorder(app)
        return try{
            rec.setAudioSource(MediaRecorder.AudioSource.VOICE_CALL);rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);rec.setOutputFile(tmp.absolutePath);rec.prepare();rec.start()
            recorder=rec;partial=tmp;callId=e.id;info=JSONObject().put("name",e.name).put("number",e.number).put("at",System.currentTimeMillis())
            true
        } catch(ex:Exception){rec.release();tmp.delete();false}
    }
    fun stop(id:String?){
        if(callId==null || callId!=id)return
        val rec=recorder?:return;val tmp=partial!!
        val ok=runCatching{rec.stop()}.isSuccess;rec.release();recorder=null;callId=null
        if(ok && tmp.length()>0 && tmp.renameTo(File(dir,tmp.nameWithoutExtension+".m4a")))File(dir,tmp.nameWithoutExtension+".json").writeText(info.toString())
        else tmp.delete()
        partial=null;info=null
    }
    fun list():List<Clip> = dir.listFiles().orEmpty().filter{it.extension=="json"}.mapNotNull{f->runCatching{
        val j=JSONObject(f.readText());val ext=j.optString("extension","m4a").takeIf{it.matches(Regex("[a-z0-9]{1,8}"))} ?: error("Invalid recording format")
        val audio=File(dir,f.nameWithoutExtension+"."+ext)
        require(audio.isFile);Clip(f.nameWithoutExtension,j.getString("name"),j.optString("number"),j.getLong("at"),audio)
    }.getOrNull()}.sortedByDescending{it.at}
    fun importAudio(uri:Uri, title:String,number:String){
        val mime=app.contentResolver.getType(uri).orEmpty();require(mime.startsWith("audio/"))
        val ext=android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.takeIf{it.matches(Regex("[a-z0-9]{1,8}"))} ?: "audio"
        val id=UUID.randomUUID().toString();val tmp=File(dir,"$id.partial")
        try{
            app.contentResolver.openInputStream(uri)!!.use {input->tmp.outputStream().use {out->
                val buf=ByteArray(65536); var total=0L
                while(true){val n=input.read(buf);if(n<0)break;total+=n;require(total<=256L*1024*1024);out.write(buf,0,n)}
                require(total>0)
            }}
            require(tmp.renameTo(File(dir,"$id.$ext")))
            File(dir,"$id.json").writeText(JSONObject().put("extension",ext).put("name",title).put("number",number).put("at",System.currentTimeMillis()).toString())
        }finally{tmp.delete()}
    }
    fun delete(c:Clip){check(c.file.delete());File(dir,c.id+".json").delete()}
}
