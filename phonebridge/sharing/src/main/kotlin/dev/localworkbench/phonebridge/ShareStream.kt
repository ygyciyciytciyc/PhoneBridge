package dev.localworkbench.phonebridge

import android.content.Context
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.security.cert.X509Certificate
import javax.net.ssl.*

/** Same manifest, resume offsets, checksum and receipt on the local TLS and Internet DTLS transports. */
object ShareStream {
    private const val MAGIC=0x50424631
    private const val RESUME=0x50424632
    private const val WEB=0x50424633
    private const val UPLOAD=0x50425533
    private fun header(out:DataOutputStream,text:String,max:Int=65536) {
        val data=text.toByteArray();require(data.size in 1..max);out.writeInt(data.size);out.write(data);out.flush()
    }
    private fun header(input:DataInputStream,max:Int=65536):String {
        val n=input.readInt();require(n in 1..max);return ByteArray(n).also(input::readFully).decodeToString()
    }
    private suspend fun optional(work:suspend()->String):String=try{work()}catch(e:Exception){currentCoroutineContext().ensureActive();"local"}
    private suspend fun setup(sender:Boolean,h:FileHandoff?,i:DataInputStream,o:DataOutputStream) {
        if(sender){
            val req=header(i);require(req=="internet" || req=="local")
            val offer=if(req=="internet" && h!=null)optional{h.offer()} else "local"
            header(o,offer);if(offer=="local")return
            val answer=header(i);if(answer=="local")return
            val result=optional{h!!.finish(answer);"ready"};header(o,result);if(result=="ready")h!!.arm()
        }else{
            header(o,if(h!=null)"internet" else "local");val offer=header(i);if(offer=="local")return
            val answer=if(h!=null)optional{h.answer(offer)} else "local";header(o,answer);if(answer=="local")return
            if(header(i)=="ready")h!!.arm()
        }
    }
    private suspend fun outgoing(i:DataInputStream,o:DataOutputStream,g:ShareGrant,sources:List<ShareSource>,resume:Boolean,web:Boolean,h:FileHandoff?,
                                started:(List<FileMeta>)->Unit,progress:(Long)->Unit,reused:(List<FileCursor>)->Unit,probe:TransferProbe?) {
        val files=sources.map{it.meta};header(o,wire.encodeToString(files),MANIFEST_BYTES)
        val plan=if(resume){
            val reply=header(i,CURSOR_BYTES)
            receiverFileLimit(reply)?.let { throw FileCountExceeded(files.size,it,true) }
            validateCursors(files,wire.decodeFromString<List<FileCursor>>(reply))
        } else files.map{FileCursor()}
        if(web)setup(true,h.takeIf { files.indices.any{j->plan[j].offset<files[j].size} },i,o)
        withContext(Dispatchers.Main.immediate){started(files);reused(plan)}
        var nBytes=0L;val buffer=ByteArray(128*1024)
        for((index,src) in sources.withIndex())src.open(plan[index].offset).use{file->
            var remaining=src.meta.size-plan[index].offset
            while(remaining>0){currentCoroutineContext().ensureActive();val n=file.readPayload(buffer,minOf(remaining,if(web && nBytes==0L)32768L else buffer.size.toLong()).toInt(),probe);if(n<0)throw EOFException("Source file changed");o.write(buffer,0,n);if(web && nBytes==0L)o.flush();remaining-=n;nBytes+=n;progress(nBytes)}
            check(file.read()==-1){"Source file changed"}
        }
        o.flush();require(header(i)=="saved/"+g.id){"Receiver did not confirm delivery"}
    }
    private suspend fun incoming(ctx:Context,i:DataInputStream,o:DataOutputStream,g:ShareGrant,resume:Boolean,web:Boolean,h:FileHandoff?,manifest:(List<FileMeta>)->Unit,
                                peer:String,started:(List<FileMeta>)->Unit,progress:(Long)->Unit,reused:(List<FileCursor>)->Unit,allowed:()->Boolean,committed:()->Boolean,markCommitted:()->Unit,probe:TransferProbe?):List<FileMeta> {
        val files=wire.decodeFromString<List<FileMeta>>(header(i,MANIFEST_BYTES))
        val limit=(ctx.applicationContext as? SharingApplication)?.loadedPrefs()?.fileLimit ?: SHARE_DEFAULT_FILES
        if(files.size>limit && resume)header(o,"limit/"+limit)
        checkManifest(files,limit);manifest(files)
        if(committed()){
            check(resume && withContext(Dispatchers.Main.immediate){allowed()})
            val plan=files.map{FileCursor(it.size,true)}
            header(o,wire.encodeToString(plan),CURSOR_BYTES);if(web)setup(false,null,i,o)
            withContext(Dispatchers.Main.immediate){started(files);reused(plan)}
            header(o,"saved/"+g.id);return files
        }
        ShareDownloads(ctx,files,peer,probe).use{d->
            val plan=if(resume)d.prepare() else files.map{FileCursor()}
            if(resume)header(o,wire.encodeToString(plan),CURSOR_BYTES)
            if(web)setup(false,h.takeIf { files.indices.any{j->plan[j].offset<files[j].size} },i,o)
            withContext(Dispatchers.Main.immediate){started(files);reused(plan)}
            var nBytes=0L;val buffer=ByteArray(128*1024)
            for((idx,f) in files.withIndex()){
                var left=f.size-plan[idx].offset
                while(left>0){currentCoroutineContext().ensureActive();val n=i.read(buffer,0,minOf(left,if(web && nBytes<32768)32768-nBytes else buffer.size.toLong()).toInt());if(n<0)throw EOFException()
                    d.write(buffer,n);nBytes+=n;left-=n;progress(nBytes)}
                d.finish(f.hash)
            }
            check(withContext(Dispatchers.Main.immediate){allowed()}){"Permission to receive was withdrawn"};d.commit();markCommitted();header(o,"saved/"+g.id)
        };return files
    }
    private suspend fun <T> serve(route:ShareRoute,g:ShareGrant,upload:Boolean,probe:TransferProbe?,interrupt:(Closeable)->Unit,body:suspend(DataInputStream,DataOutputStream,Int)->T):T {
        val server=ShareKeys.tls.first.serverSocketFactory.createServerSocket() as SSLServerSocket
        interrupt(server);server.use{
            it.reuseAddress=true;it.bind(InetSocketAddress(route.local,g.port));it.soTimeout=1500
            val deadline=android.os.SystemClock.elapsedRealtime()+85_000
            while(android.os.SystemClock.elapsedRealtime()<deadline){
                currentCoroutineContext().ensureActive();val socket=try{it.accept() as SSLSocket}catch(_:SocketTimeoutException){continue}
                socket.use{peer->
                    if((!route.owner || route.host!=route.local) && peer.inetAddress!=route.host)return@use
                    interrupt(peer);try{
                        peer.soTimeout=4000
                        val i=DataInputStream(BufferedInputStream(peer.inputStream,128*1024));val o=DataOutputStream(BufferedOutputStream(peer.outputStream,128*1024))
                        val protocol=runCatching{peer.startHandshake();val m=i.readInt()
                            if((if(upload)m==UPLOAD else m in setOf(MAGIC,RESUME,WEB)) && ShareKeys.matches(header(i),g.token))m else 0}.getOrDefault(0)
                        if(protocol==0)return@use
                        peer.soTimeout=600_000;return probe?.attach(peer).use { body(i,o,protocol) }
                    }finally{interrupt(server)}
                }
            };throw SocketTimeoutException("Receiver did not join the Wi-Fi Direct group")
        }
    }
    private suspend fun <T> client(route:ShareRoute,g:ShareGrant,protocol:Int,probe:TransferProbe?,interrupt:(Closeable)->Unit,body:suspend(DataInputStream,DataOutputStream)->T):T {
        val trust=object:X509TrustManager{
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,auth:String)=throw java.security.cert.CertificateException()
            override fun checkServerTrusted(chain:Array<X509Certificate>,auth:String){if(chain.firstOrNull()?.publicKey?.encoded?.let(::digest)!=g.pin)throw java.security.cert.CertificateException("Sharing key changed")}
        }
        val ssl=SSLContext.getInstance("TLS").apply{init(null,arrayOf(trust),null)};var raw:Socket?=null
        withTimeout(28_000){while(raw==null){val s=Socket();interrupt(s);try{s.bind(InetSocketAddress(route.local,0));s.connect(InetSocketAddress(route.host,g.port),1800);raw=s}
            catch(e:IOException){s.close();delay(300);probe?.retry("TCP reconnect")}}}
        raw!!.use{sock->(ssl.socketFactory.createSocket(sock,route.host.hostAddress,g.port,true) as SSLSocket).use{peer->
            interrupt(peer);peer.soTimeout=60_000;peer.startHandshake()
            val i=DataInputStream(BufferedInputStream(peer.inputStream,128*1024));val o=DataOutputStream(BufferedOutputStream(peer.outputStream))
            o.writeInt(protocol);header(o,g.token);return probe?.attach(sock).use { body(i,o) }
        }}
    }
    private suspend fun <T> handoff(h:FileHandoff?,probe:TransferProbe?,direct:suspend()->T,online:suspend(DataInputStream,DataOutputStream)->T):T =
        try{direct()}catch(e:IOException){
            currentCoroutineContext().ensureActive()
            if(h==null || !h.canSwitch || (e !is SocketException && e !is SSLException && e !is EOFException && e !is SocketTimeoutException))throw e
            h.continueTransfer(probe,online)
        }
    suspend fun send(route:ShareRoute,g:ShareGrant,sources:List<ShareSource>,started:(List<FileMeta>)->Unit,progress:(Long)->Unit,
                     reused:(List<FileCursor>)->Unit={},web:FileHandoff?=null,probe:TransferProbe?=null,interrupt:(Closeable)->Unit)=withContext(Dispatchers.IO){
        probe?.route("Wi-Fi Direct TCP",route.iface,route.mhz)
        handoff(web,probe,{serve(route,g,false,probe,interrupt){i,o,v->outgoing(i,o,g,sources,v!=MAGIC,v==WEB,web,started,progress,reused,probe)}},
            {i,o->outgoing(i,o,g,sources,true,false,null,started,progress,reused,probe)})
    }
    suspend fun receive(ctx:Context,route:ShareRoute,g:ShareGrant,started:(List<FileMeta>)->Unit,progress:(Long)->Unit,stillAllowed:()->Boolean={true},
                        reused:(List<FileCursor>)->Unit={},web:FileHandoff?=null,upload:List<FileMeta>?=null,peerKey:String=g.pin,probe:TransferProbe?=null,interrupt:(Closeable)->Unit):List<FileMeta> =withContext(Dispatchers.IO){
        var published=false;var expected=upload
        fun manifest(f:List<FileMeta>){if(expected!=null)require(expected==f){"Transfer manifest changed"} else expected=f}
        val v=if(upload!=null || g.version>=3 && web!=null) WEB else if(g.version>=2)RESUME else MAGIC
        probe?.route("Wi-Fi Direct TCP",route.iface,route.mhz)
        handoff(web,probe,{
            suspend fun run(i:DataInputStream,o:DataOutputStream)=incoming(ctx,i,o,g,v!=MAGIC,v==WEB,web,::manifest,peerKey,started,progress,reused,stillAllowed,{published},{published=true},probe)
            if(upload!=null)serve(route,g,true,probe,interrupt){i,o,_->run(i,o)} else client(route,g,v,probe,interrupt){i,o->run(i,o)}
        },{i,o->incoming(ctx,i,o,g,true,false,null,::manifest,peerKey,started,progress,reused,stillAllowed,{published},{published=true},probe)})
    }
}
