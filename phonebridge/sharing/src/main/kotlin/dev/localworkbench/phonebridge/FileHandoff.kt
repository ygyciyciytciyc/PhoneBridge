package dev.localworkbench.phonebridge

import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import java.io.*
import java.net.NetworkInterface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Ordered byte stream over the file-only SCTP channel. Credits bound unconsumed data to 256 KiB. */
internal class RtcFilePipe(private val safe:()->Boolean):Closeable {
    @Volatile var peer:LocationPeer?=null
    private val frames=LinkedBlockingQueue<ByteArray>(272)
    private val ack=AtomicLong();@Volatile private var sent=0L
    @Volatile private var stopped=false;private var consumed=0L;private var lastAck=0L
    @Volatile private var activity=SystemClock.elapsedRealtime()
    fun binary(b:ByteArray){activity=SystemClock.elapsedRealtime();if(!frames.offer(b))close()}
    fun message(m:JsonObject){if(m.s("op")=="credit"){val n=m.l("bytes");if(n in ack.get()..sent){ack.set(n);activity=SystemClock.elapsedRealtime()}else close()}}
    private fun checkOpen(){if(stopped || !safe() || SystemClock.elapsedRealtime()-activity>90_000)throw IOException("Internet file connection interrupted")}
    val input=object:InputStream(){
        var block=ByteArray(0);var pos=0
        override fun read():Int {val a=ByteArray(1);read(a);return a[0].toInt() and 255}
        override fun read(b:ByteArray,o:Int,l:Int):Int{
            if(l==0)return 0
            while(pos==block.size){checkOpen();block=frames.poll(200,TimeUnit.MILLISECONDS) ?:continue;pos=0}
            checkOpen();val n=minOf(l,block.size-pos);block.copyInto(b,o,pos,pos+n);pos+=n;consumed+=n
            if(consumed-lastAck>=32768 && peer?.send(obj("op" to "credit","bytes" to consumed))==true)lastAck=consumed
            return n
        }
    }
    val output=object:OutputStream(){
        override fun write(v:Int)=write(byteArrayOf(v.toByte()),0,1)
        override fun write(b:ByteArray,o:Int,l:Int){var p=o;var left=l
            while(left>0){checkOpen();val n=minOf(16384,left)
                if(sent+n-ack.get()>262144){Thread.sleep(8);continue}
                sent+=n
                if(peer?.sendBinary(b,p,n)!=true){sent-=n;Thread.sleep(8);continue}
                p+=n;left-=n;activity=SystemClock.elapsedRealtime()
            }
        }
    }
    override fun close(){stopped=true}
}

/** The local, authenticated file socket exchanges ICE addresses, DTLS fingerprints and a one-transfer nonce.
 * The standby channel carries control only. File payload uses a separate, network-restricted DTLS connection. */
class FileHandoff(private val app:SharingApplication,val grant:ShareGrant,private val sender:Boolean,private val name:String,
                  private val route:ShareRoute,private val allowed:()->Boolean,private val change:(String)->Unit,
                  private val dropLocal:()->Unit,private val controlNetwork:LocationNetwork=LocationNetwork.AUTOMATIC,private val releaseNearby:suspend()->Unit={}):Closeable {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val opened=CompletableDeferred<Unit>()
    private val queue=Channel<JsonObject>(48);private val pending=mutableListOf<JsonObject>()
    @Volatile private var nonce="";@Volatile private var signal:LocationPeer?=null
    @Volatile var armed=false;private set
    @Volatile private var local=true;@Volatile private var cancelled=false
    @Volatile private var pipe:RtcFilePipe?=null;@Volatile private var dataPeer:LocationPeer?=null
    @Volatile private var round=0;val standbyReady get()=armed && opened.isCompleted
    private var once=false;private var watcher:Job?=null
    private fun live() = !cancelled && app.prefs.value.internetFileHandoff && allowed()
    private fun checkLive(){if(!live())throw FileConsentException("Internet continuation was cancelled or disabled")}
    private fun msg(op:String,epoch:Int=round,value:String="")=obj("op" to op,"id" to grant.id,"key" to nonce,"round" to epoch,"value" to value)
    private fun makeSignal()=LocationPeer(app,scope,{opened.complete(Unit)},{m->
        if(m.s("id")==grant.id && nonce.isNotBlank() && ShareKeys.matches(m.s("key"),nonce)){
            when(m.s("op")){
                "abort"->{cancelled=true;pipe?.close();queue.close(FileConsentException("The other device stopped the transfer"));if(armed && local)dropLocal()}
                "switch"->{if(armed && local)dropLocal()}
                "localOnly"->{armed=false;if(!local){cancelled=true;pipe?.close();queue.close(FileConsentException("The other device disabled internet continuation"))}}
                "retry"->{if(m.l("round")==round.toLong())pipe?.close()}
                "ready","offer","answer","dataReady","done"->if(!queue.trySend(m).isSuccess){cancelled=true;pipe?.close()}
            }
        }
    },{ /* The local transfer can finish even without an internet route. */ },network=controlNetwork,label="pb-files-control-1").also{it.exclude(route);signal=it}
    private fun packet(sdp:String)=obj("v" to 1,"id" to grant.id,"key" to nonce,"sdp" to sdp).toString()
    private fun parse(s:String):JsonObject{val m=wire.parseToJsonElement(s).jsonObject;require(m.l("v")==1L && m.s("id")==grant.id && m.s("key").matches(Regex("[A-Za-z0-9_-]{32}")));return m}
    suspend fun offer():String=withContext(Dispatchers.Main.immediate){checkLive();nonce=b64(ShareKeys.randomBytes(24));packet(makeSignal().offer())}
    suspend fun answer(raw:String):String=withContext(Dispatchers.Main.immediate){checkLive();val m=parse(raw);nonce=m.s("key");packet(makeSignal().answer(m.s("sdp")))}
    suspend fun finish(raw:String)=withContext(Dispatchers.Main.immediate){val m=parse(raw);require(ShareKeys.matches(nonce,m.s("key")));signal!!.finish(m.s("sdp"))}
    fun arm(){
        armed=true;android.util.Log.i("PhoneBridgeFiles","Internet continuation ticket exchanged")
        watcher=scope.launch{var absent=0
            while(isActive && local && !cancelled){delay(650)
                if(!app.prefs.value.internetFileHandoff){signal?.send(msg("localOnly"));armed=false;return@launch}
                if(!live()){abort();return@launch}
                val present=withContext(Dispatchers.IO){runCatching{NetworkInterface.getByName(route.iface)?.inetAddresses?.toList()?.any{it==route.local}==true}.getOrDefault(false)}
                absent=if(present)0 else absent+1
                if(absent>=2){dropLocal();return@launch}
            }
        }
    }
    fun abort(){cancelled=true;if(nonce.isNotEmpty())signal?.send(msg("abort"));pipe?.close();queue.close(FileConsentException("Transfer cancelled"))}
    val canSwitch get()=armed && live()
    private suspend fun send(m:JsonObject){withTimeout(35_000){while(true){checkLive();if(signal?.send(m)==true)break;delay(90)}}}
    private suspend fun take(op:String,e:Int):JsonObject=withTimeout(150_000){
        while(true){
            checkLive()
            val n=pending.indexOfFirst{it.s("op")==op && it.l("round")==e.toLong()};if(n>=0)return@withTimeout pending.removeAt(n)
            val m=queue.receive()
            if(m.s("op")==op && m.l("round")==e.toLong())return@withTimeout m
            if(m.l("round")>=e && pending.size<30)pending+=m
        };@Suppress("UNREACHABLE_CODE") error("No reply")
    }
    suspend fun <T> continueTransfer(probe:TransferProbe?=null,block:suspend(DataInputStream,DataOutputStream)->T):T=withContext(Dispatchers.IO){
        local=false;watcher?.cancel();checkLive()
        withContext(Dispatchers.Main.immediate){change("Preparing internet P2P");app.fileNetworks.notice("Wi-Fi Direct disconnected. Preparing a direct internet connection.")}
        // Restore ordinary WLAN early for an owned temporary group. A shared desktop call group has no release callback.
        withContext(Dispatchers.Main.immediate){releaseNearby()}
        // The old Wi-Fi default may linger just after leaving range.
        delay(700)
        if(withTimeoutOrNull(35_000){opened.await();true}!=true)throw IOException("No direct internet path to the peer. The partial file was kept.")
        send(msg("switch",0))
        var previous:Exception?=null
        for(e in 1..3){
            round=e;checkLive()
            probe?.retry(if(e==1)"Internet handoff" else "Internet reconnect")
            val path=withTimeoutOrNull(30_000){var p=app.fileNetworks.path();while(p==null){delay(300);checkLive();p=app.fileNetworks.path()};p}
                ?:throw IOException("No eligible internet connection. The partial file was kept.")
            once=app.fileNetworks.permit(grant.id,name,path,once) || once
            val network = app.getSystemService(android.net.ConnectivityManager::class.java)
            val networkType = if(path.mode==LocationNetwork.CELLULAR) "mobile data" else "Wi-Fi"
            probe?.route("WebRTC · $networkType", network.getLinkProperties(path.network)?.interfaceName.orEmpty())
            fun safe():Boolean{
                if(!live())return false
                val p=app.fileNetworks.path() ?:return false
                return p.network==path.network && p.mode==path.mode && (!p.metered || (once && !app.sharing.queueBlocksMetered && app.prefs.value.mobileFiles!=MobileFiles.BLOCK))
            }
            val ch=RtcFilePipe(::safe);pipe=ch;val go=CompletableDeferred<Unit>()
            val rtc=withContext(Dispatchers.Main.immediate){LocationPeer(app,scope,{go.complete(Unit)},ch::message,{ch.close()},ch::close,path.mode,
                label="pb-files-data-1",binary=ch::binary).also{it.exclude(route);ch.peer=it;dataPeer=it}}
            try {
                send(msg("ready",e));take("ready",e)
                if(sender){
                    val sdp=withContext(Dispatchers.Main.immediate){rtc.offer()};send(msg("offer",e,sdp));val remote=take("answer",e).s("value")
                    withContext(Dispatchers.Main.immediate){rtc.finish(remote)}
                }else{val remote=take("offer",e).s("value");val sdp=withContext(Dispatchers.Main.immediate){rtc.answer(remote)};send(msg("answer",e,sdp))}
                if(withTimeoutOrNull(24_000){go.await();true}!=true)throw IOException("The networks did not establish a direct internet path")
                if(!safe())throw IOException("The internet network changed")
                send(msg("dataReady",e));take("dataReady",e)
                val label=if(path.mode==LocationNetwork.CELLULAR)"Internet P2P · mobile data" else "Internet P2P · Wi-Fi"
                withContext(Dispatchers.Main.immediate){change(label);app.fileNetworks.notice("Continuing the transfer over "+label.substringAfter(" · ")+".")}
                val selected=rtc.pathTypes();android.util.Log.i("PhoneBridgeFiles","File payload authorized on "+path.mode+"; selected="+selected?.first+"/"+selected?.second)
                val result=coroutineScope {
                    val latency = probe?.let { meter -> launch {
                        while(isActive) {
                            rtc.roundTripMicros()?.let(meter::internetLatency)
                            delay(1000)
                        }
                    } }
                    try { block(DataInputStream(BufferedInputStream(ch.input,65536)),DataOutputStream(BufferedOutputStream(ch.output,32768))) }
                    finally { latency?.cancelAndJoin() }
                }
                if(sender){send(msg("done",e));delay(450)} else withTimeoutOrNull(4500){take("done",e)}
                return@withContext result
            }catch(x:IOException){checkLive();if(x is FileConsentException)throw x;previous=x;signal?.send(msg("retry",e))}
            finally{ch.close();pipe=null;withContext(NonCancellable+Dispatchers.Main.immediate){rtc.close();dataPeer=null}}
        }
        throw IOException("Internet transfer interrupted. Retry to resume.",previous)
    }
    override fun close(){local=false;armed=false;watcher?.cancel();pipe?.close();signal?.close();signal=null;scope.cancel()}
}
