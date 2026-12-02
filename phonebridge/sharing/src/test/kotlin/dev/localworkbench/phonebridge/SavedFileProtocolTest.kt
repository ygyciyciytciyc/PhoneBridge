package dev.localworkbench.phonebridge
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.concurrent.*

class SavedFileProtocolTest {
    @Test fun defaultsAndEveryScopeCombination(){
        val old=wire.decodeFromString<Prefs>("{}")
        assertFalse(old.backgroundFiles);assertFalse(old.verifyBackgroundFiles);assertEquals(PhoneFileTransport.DIRECT,old.phoneFileTransport)
        for(s in PhoneFileTransport.entries)for(r in PhoneFileTransport.entries)for(bg in listOf(false,true)){
            val expected=PhoneFileTransport.ALWAYS in listOf(s,r) || (bg && PhoneFileTransport.BACKGROUND in listOf(s,r))
            assertEquals(expected,useBluetooth(s,r,bg))
        }
    }
    class Link:AutoCloseable {
        val ai=PipedInputStream(128*1024);val bi=PipedInputStream(128*1024)
        val aout=PipedOutputStream(bi);val bout=PipedOutputStream(ai)
        @Volatile var corrupt=false
        val wireOut=object:OutputStream(){
            override fun write(b:Int)=aout.write(b)
            override fun write(b:ByteArray,off:Int,len:Int){
                val data=b.copyOfRange(off,off+len);if(corrupt && data.size>16)data[data.lastIndex]=(data.last().toInt() xor 1).toByte();aout.write(data)
            }
        }
        override fun close(){listOf(ai,bi,aout,bout).forEach{runCatching{it.close()}}}
    }
    @Test fun secureFileRecordsAndIdentity(){
        val exec=Executors.newSingleThreadExecutor();val k=ShareKeys.randomBytes(32)
        try{Link().use{l->
            val server=exec.submit<Pair<String,SavedFileChannel>>{SavedFileChannel.accept(l.bi,l.bout,mapOf("alice" to k),"bob")}
            val a=SavedFileChannel.connect(l.ai,l.wireOut,k,"alice","bob");val(id,b)=server.get(3,TimeUnit.SECONDS)
            assertEquals("alice",id);val chunk=ShareKeys.randomBytes(SavedFileChannel.CHUNK)
            a.write(chunk);assertArrayEquals(chunk,b.read(chunk.size));b.text("confirmed");assertEquals("confirmed",a.text(16))
            l.corrupt=true;a.write(chunk);assertThrows(javax.crypto.AEADBadTagException::class.java){b.read()}
        }}finally{exec.shutdownNow()}
    }
    @Test fun largeOfferAndCursorRecordsStayBounded(){
        val exec=Executors.newSingleThreadExecutor();val k=ShareKeys.randomBytes(32)
        try{Link().use{l->
            val server=exec.submit<Pair<String,SavedFileChannel>>{SavedFileChannel.accept(l.bi,l.bout,mapOf("alice" to k),"bob")}
            val a=SavedFileChannel.connect(l.ai,l.aout,k,"alice","bob");val b=server.get(3,TimeUnit.SECONDS).second
            val files=List(SHARE_MAX_FILES){FileMeta("capture-图-"+it+".jpg",4,"image/jpeg","a".repeat(64))}
            val manifest=wire.encodeToString(files);assertTrue(manifest.toByteArray().size>SavedFileChannel.MAX)
            val plan=wire.encodeToString(files.map{FileCursor(it.size,true)})
            val worker=exec.submit{assertEquals(manifest,b.readMetadata(MANIFEST_BYTES));b.writeMetadata(plan,CURSOR_BYTES)}
            a.writeMetadata(manifest,MANIFEST_BYTES);assertEquals(plan,a.readMetadata(CURSOR_BYTES));worker.get(5,TimeUnit.SECONDS)
            a.text("metadata/"+(MANIFEST_BYTES+1));assertThrows(IllegalArgumentException::class.java){b.readMetadata(MANIFEST_BYTES)}
        }}finally{exec.shutdownNow()}
    }
    @Test fun limitsMigratePersistAndValidateStagedIndices(){
        assertEquals(SHARE_DEFAULT_FILES,wire.decodeFromString<Prefs>("{}").fileLimit)
        assertEquals(1500,wire.decodeFromString<Prefs>(wire.encodeToString(Prefs(maxFiles=1500))).fileLimit)
        assertEquals(SHARE_DEFAULT_FILES,Prefs(maxFiles=0).fileLimit)
        assertTrue(listOf("0","99","100","1001","2047").all(::validStageIndex))
        assertFalse(listOf("../0","00","2048","-1","12/1").any(::validStageIndex))
    }
    @Test fun strangerCannotSendEvenAnOffer(){
        val exec=Executors.newSingleThreadExecutor()
        try{Link().use{l->
            val server=exec.submit{try{SavedFileChannel.accept(l.bi,l.bout,mapOf("alice" to ShareKeys.randomBytes(32)),"bob");fail()}finally{l.bout.close()}}
            assertThrows(IOException::class.java){SavedFileChannel.connect(l.ai,l.aout,ShareKeys.randomBytes(32),"alice","bob")}
            assertTrue(assertThrows(ExecutionException::class.java){server.get(3,TimeUnit.SECONDS)}.cause is IOException)
        }}finally{exec.shutdownNow()}
    }
    @Test fun bluetoothHintsExpireAndBindEndpoint(){
        val key=ShareKeys.randomBytes(32);val data=BluetoothFileRadio.beacon(key,"bob",163,100)
        assertEquals(10,data.size);assertEquals("bob" to 163,BluetoothFileRadio.recognize(data,mapOf("bob" to key),101))
        assertNull(BluetoothFileRadio.recognize(data,mapOf("bob" to key),103))
        assertNull(BluetoothFileRadio.recognize(data,mapOf("alice" to key),100))
        data[1]++;assertNull(BluetoothFileRadio.recognize(data,mapOf("bob" to key),100))
    }
}
