package dev.localworkbench.phonebridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.Base64

@Serializable data class ClipboardFile(val name:String, val mime:String, val data:String)

@Serializable data class ClipboardContent(
    val text:String="", val html:String="", val files:List<ClipboardFile> = emptyList(), val image:Boolean=false
) {
    val format:String get() = when { image -> "Image"; files.isNotEmpty() -> "Files"; html.isNotEmpty() -> "Formatted text"; else -> "Text" }
    val label:String get() = if(files.isEmpty()) text else files.joinToString(", "){it.name}
    fun valid():Boolean {
        if(text.toByteArray().size>PersonalLimits.TEXT || html.toByteArray().size>96*1024) return false
        if(files.isEmpty()) return !image && text.isNotEmpty()
        if(text.isNotEmpty() || html.isNotEmpty() || files.size>8 || image && (files.size!=1 || files[0].mime !in imageTypes))return false
        var bytes=0
        for(file in files) {
            if(!safeName(file.name) || !mimePattern.matches(file.mime) || file.data.length>(MAX_BYTES+2)/3*4)return false
            val decoded=try { Base64.getDecoder().decode(file.data) } catch(_:IllegalArgumentException){return false}
            bytes+=decoded.size
            if(bytes>MAX_BYTES || Base64.getEncoder().encodeToString(decoded)!=file.data || image && !imageBytes(file.mime,decoded))return false
        }
        return true
    }
    fun packet():JsonObject = if(files.isEmpty() && html.isEmpty())obj("text" to text)
        else obj("clip" to wire.encodeToJsonElement(this),"text" to text.takeIf { it.isNotEmpty() })
    companion object {
        const val MAX_BYTES=2*1024*1024
        const val MAX_WIRE=3*1024*1024+4096
        val imageTypes=setOf("image/png","image/jpeg","image/gif","image/webp")
        private val mimePattern=Regex("[a-z0-9][a-z0-9.+_-]{0,63}/[a-z0-9][a-z0-9.+_-]{0,63}")
        fun safeName(s:String)=s.isNotBlank() && s!="." && s!=".." && s.toByteArray().size<=200 && s.none{it.isISOControl() || it=='/' || it=='\\'}
        fun imageBytes(mime:String,b:ByteArray):Boolean = when(mime){
            "image/png"->b.size>=8 && b.copyOfRange(0,8).contentEquals(byteArrayOf(-119,80,78,71,13,10,26,10))
            "image/jpeg"->b.size>=3 && b[0]==(-1).toByte() && b[1]==(-40).toByte() && b[2]==(-1).toByte()
            "image/gif"->b.size>=6 && b.copyOfRange(0,6).decodeToString() in setOf("GIF87a","GIF89a")
            "image/webp"->b.size>=12 && b.copyOfRange(0,4).decodeToString()=="RIFF" && b.copyOfRange(8,12).decodeToString()=="WEBP"
            else->false
        }
        fun fromPacket(packet:JsonObject):ClipboardContent? = runCatching {
            val content=packet["clip"]?.let {wire.decodeFromJsonElement<ClipboardContent>(it)} ?: ClipboardContent(packet.s("text"))
            content.takeIf{it.valid()}
        }.getOrNull()
    }
}
