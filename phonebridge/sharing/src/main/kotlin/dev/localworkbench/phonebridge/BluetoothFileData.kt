package dev.localworkbench.phonebridge

import android.bluetooth.BluetoothSocket
import android.content.Context
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal object BluetoothFileData {
    /** A slow file may take hours. Only a stalled link is timed out. */
    private suspend fun <T> active(socket:BluetoothSocket,block:suspend (()->Unit)->T):T=coroutineScope {
        val last=AtomicLong(android.os.SystemClock.elapsedRealtime())
        val watchdog=launch(Dispatchers.IO) { while(isActive){delay(5000);if(android.os.SystemClock.elapsedRealtime()-last.get()>600_000){runCatching{socket.close()};break}} }
        try { withContext(Dispatchers.IO){ block { last.set(android.os.SystemClock.elapsedRealtime()) } } }
        finally {watchdog.cancel()}
    }
    suspend fun send(socket:BluetoothSocket,ch:SavedFileChannel,id:String,files:List<ShareSource>,progress:(Long)->Unit,resume:Boolean=false,reused:(List<FileCursor>)->Unit={},probe:TransferProbe?=null)=active(socket) { beat->
        val manifest=files.map{it.meta};val plan=if(resume)validateCursors(manifest,wire.decodeFromString<List<FileCursor>>(ch.readMetadata(CURSOR_BYTES))) else manifest.map{FileCursor()}
        withContext(Dispatchers.Main.immediate){reused(plan)};beat()
        var count=0L;val buf=ByteArray(SavedFileChannel.CHUNK)
        for((i,file) in files.withIndex())file.open(plan[i].offset).use { input->
            var remaining=file.meta.size-plan[i].offset
            while(remaining>0){currentCoroutineContext().ensureActive();val n=input.readPayload(buf,minOf(remaining,buf.size.toLong()).toInt(),probe);if(n<0)throw IOException("Source file changed")
                ch.write(buf,n);beat();remaining-=n;count+=n;progress(count)}
            check(input.read()==-1){"Source file changed"}
        }
        check(ch.text(128)=="saved/"+id){"Receiver did not confirm delivery"}
        runCatching { ch.text("ack/"+id) };Unit
    }
    suspend fun receive(app:Context,socket:BluetoothSocket,ch:SavedFileChannel,offer:SavedFileOffer,progress:(Long)->Unit,
                        reused:(List<FileCursor>)->Unit={},probe:TransferProbe?=null,stillAllowed:suspend ()->Boolean)=active(socket) { beat->
        ShareDownloads(app,offer.files,offer.pin,probe).use { downloads->
            val plan=if(offer.version>=2)downloads.prepare() else offer.files.map{FileCursor()}
            if(offer.version>=2)ch.writeMetadata(wire.encodeToString(plan),CURSOR_BYTES);beat();withContext(Dispatchers.Main.immediate){reused(plan)}
            var bytes=0L
            for((i,f) in offer.files.withIndex()) {
                var left=f.size-plan[i].offset
                while(left>0){currentCoroutineContext().ensureActive();val piece=ch.read(minOf(left,SavedFileChannel.CHUNK.toLong()).toInt())
                    downloads.write(piece,piece.size);left-=piece.size;bytes+=piece.size;beat();progress(bytes)}
                downloads.finish(f.hash)
            }
            if(!withContext(Dispatchers.Main.immediate){stillAllowed()})throw IOException("Permission to receive was withdrawn")
            downloads.commit();ch.text("saved/"+offer.id)
            // Some LE stacks discard queued output when the receiver immediately closes its socket.
            // Keep the channel open until the sender has read the delivery receipt.
            val linger=CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO){delay(4500);runCatching{socket.close()}}
            try{runCatching{ch.text(128)=="ack/"+offer.id}}finally{linger.cancel()}
            Unit
        }
    }
}
