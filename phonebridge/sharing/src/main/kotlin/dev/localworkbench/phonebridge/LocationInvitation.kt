package dev.localworkbench.phonebridge

import kotlinx.serialization.json.*
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object LocationInvitation {
    const val PREFIX="phonebridge://location#"
    fun encode(peer:ShareContact, payload:JsonObject):String {
        val self=ShareKeys.publicKey
        val iv=ShareKeys.randomBytes(12)
        val box=cipher(Cipher.ENCRYPT_MODE,peer.key,iv,self,peer.key)
        return PREFIX+self+"."+b64(iv+box.doFinal(payload.toString().toByteArray()))
    }
    fun from(text:String):String? = Regex("""phonebridge://location#[A-Za-z0-9_.-]+""").find(text.take(100_000))?.value
    fun sender(value:String):String = value.removePrefix(PREFIX).substringBefore('.')
    fun decode(value:String, known:List<ShareContact>):Pair<ShareContact,JsonObject> {
        require(value.startsWith(PREFIX) && value.length<=80_000)
        val peer=known.firstOrNull { it.key==sender(value) } ?: error("Save this phone with an NFC introduction first")
        val data=ShareKeys.raw(value.substringAfter('.'));require(data.size in 29..58_000)
        val box=cipher(Cipher.DECRYPT_MODE,peer.key,data.copyOfRange(0,12),peer.key,ShareKeys.publicKey)
        return peer to wire.parseToJsonElement(box.doFinal(data,12,data.size-12).decodeToString()).jsonObject
    }
    private fun cipher(mode:Int,peer:String,iv:ByteArray,from:String,to:String)=Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode,SecretKeySpec(ShareKeys.mac(ShareKeys.pair(peer),"location-invite-v1"),"AES"),GCMParameterSpec(128,iv))
        updateAAD(("PhoneBridge location v1/"+from+"/"+to).toByteArray())
    }
}
