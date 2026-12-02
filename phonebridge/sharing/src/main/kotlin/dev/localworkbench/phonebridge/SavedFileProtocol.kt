package dev.localworkbench.phonebridge

import kotlinx.serialization.Serializable
import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable enum class PhoneFileTransport(val label:String) {
    DIRECT("Wi-Fi Direct by default"), BACKGROUND("Bluetooth for background transfers"), ALWAYS("Bluetooth for all phone transfers");
    fun wantsBluetooth(background:Boolean) = this==ALWAYS || (this==BACKGROUND && background)
}
internal fun useBluetooth(sender:PhoneFileTransport, receiver:PhoneFileTransport, background:Boolean) =
    sender.wantsBluetooth(background) || receiver.wantsBluetooth(background)

@Serializable internal data class SavedFileOffer(val id:String,val pin:String,val policy:PhoneFileTransport,val files:List<FileMeta>,val version:Int=1,val bands:Int=0)

/** A fresh mutual challenge uses the secret from the original NFC exchange. Each direction
 * has its own AES-GCM key and monotonically increasing record nonce for this connection. */
internal class SavedFileChannel private constructor(
    private val input:DataInputStream, private val output:DataOutputStream,
    private val readKey:ByteArray, private val writeKey:ByteArray
) {
    companion object {
        private const val MAGIC=0x50424642
        const val CHUNK=16*1024
        const val MAX=64*1024
        private fun bytes(input:DataInputStream,n:Int) = ByteArray(n).also(input::readFully)
        private fun transcript(sender:String,receiver:String,server:ByteArray,client:ByteArray) =
            "l2cap/v1/"+sender+"/"+receiver+"/"+b64(server)+"/"+b64(client)
        private fun mac(key:ByteArray,t:String,role:String)=ShareKeys.mac(key,t+"/"+role)
        fun connect(incoming:InputStream,outgoing:OutputStream,key:ByteArray,me:String,peer:String):SavedFileChannel {
            val i=DataInputStream(BufferedInputStream(incoming));val o=DataOutputStream(BufferedOutputStream(outgoing))
            require(i.readInt()==MAGIC)
            val server=bytes(i,32);val client=ShareKeys.randomBytes(32);val t=transcript(me,peer,server,client)
            o.write(client);o.write(mac(key,t,"client"));o.flush()
            require(MessageDigest.isEqual(bytes(i,32),mac(key,t,"server"))) { "Saved phone did not authenticate" }
            return SavedFileChannel(i,o,mac(key,t,"down"),mac(key,t,"up"))
        }
        fun accept(incoming:InputStream,outgoing:OutputStream,keys:Map<String,ByteArray>,me:String):Pair<String,SavedFileChannel> {
            val i=DataInputStream(BufferedInputStream(incoming));val o=DataOutputStream(BufferedOutputStream(outgoing))
            val server=ShareKeys.randomBytes(32);o.writeInt(MAGIC);o.write(server);o.flush()
            val client=bytes(i,32);val tag=bytes(i,32)
            val peer=keys.entries.firstOrNull { (peer,key)->MessageDigest.isEqual(tag,mac(key,transcript(peer,me,server,client),"client")) }
                ?: throw IOException("Unrecognized sender")
            val t=transcript(peer.key,me,server,client)
            o.write(mac(peer.value,t,"server"));o.flush()
            return peer.key to SavedFileChannel(i,o,mac(peer.value,t,"up"),mac(peer.value,t,"down"))
        }
    }
    private var sent=0L
    private var received=0L
    private fun cipher(key:ByteArray,counter:Long,mode:Int):Cipher {
        require(counter>=0)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode,SecretKeySpec(key,"AES"),GCMParameterSpec(128,ByteBuffer.allocate(12).putInt(0).putLong(counter).array()))
        }
    }
    fun write(data:ByteArray,n:Int=data.size) {
        require(n in 1..MAX && n<=data.size)
        val enc=cipher(writeKey,sent++,Cipher.ENCRYPT_MODE).doFinal(data,0,n)
        output.writeInt(enc.size);output.write(enc);output.flush()
    }
    fun read(max:Int=MAX):ByteArray {
        require(max in 1..MAX);val n=input.readInt();require(n in 17..max+16)
        return cipher(readKey,received++,Cipher.DECRYPT_MODE).doFinal(ByteArray(n).also(input::readFully))
    }
    fun text(s:String)=write(s.toByteArray())
    fun text(max:Int)=read(max).decodeToString(throwOnInvalidSequence=true)

    // Small offers and plans retain the original one-record encoding. Large metadata is
    // split into authenticated records so an L2CAP link never needs a multi-MiB packet.
    fun writeMetadata(text:String,limit:Int) {
        val data=text.toByteArray()
        require(data.size in 1..limit && limit<=MANIFEST_BYTES)
        if(data.size<=MAX){write(data);return}
        text("metadata/"+data.size)
        var off=0
        while(off<data.size){val end=minOf(off+CHUNK,data.size);write(data.copyOfRange(off,end));off=end}
    }
    fun readMetadata(limit:Int):String {
        require(limit in 1..MANIFEST_BYTES)
        val first=text(minOf(MAX,limit))
        if(!first.startsWith("metadata/"))return first
        val size=first.removePrefix("metadata/").toInt()
        require(size in (MAX+1)..limit)
        val data=ByteArray(size);var off=0
        while(off<size){val part=read(minOf(size-off,CHUNK));part.copyInto(data,off);off+=part.size}
        return data.decodeToString(throwOnInvalidSequence=true)
    }
}
