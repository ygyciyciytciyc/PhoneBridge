package dev.localworkbench.phonebridge

import android.net.InetAddresses
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.*
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable data class FileReceiver(val id:String, val name:String)
@Serializable data class FileOffer(val id:String, val name:String, val files:List<FileMeta>)
@Serializable data class FileInbox(val phones:List<FileReceiver> = emptyList(), val offer:FileOffer? = null,
                                   val maxFiles:Int = SHARE_DEFAULT_FILES)

class EnhancedFiles(private val app:SharingApplication) {
    val inbox=MutableStateFlow<FileInbox?>(null)
    val status=MutableStateFlow("")
    val usb=FileAccessory(app)
    private var current:FileEndpoint?=null
    private var connection:List<Any?> = emptyList()

    val wiredInterface:String? get()=current?.wiredInterface
    fun reset() {
        current?.close();current=null;connection=emptyList();inbox.value=null;status.value=""
    }
    fun endpoint(p:Prefs):FileEndpoint {
        check(p.enhancedFiles)
        val pc=requireNotNull(p.filePeer){"Choose a paired desktop in Sharing settings."}
        require(pc.discoveryKey.isNotEmpty()){"Reconnect this desktop over Wi-Fi Direct once to finish pairing."}
        val route=app.link.wifi.route?.takeIf{app.link.authenticated && app.link.peerId==pc.id}
        val cable=usb.port.value
        val configured=p.fileAddresses[pc.id].orEmpty()
        val wired=if(cable==0 && configured.isNotBlank() && (p.transferPolicy.preferWired || route==null))
            runCatching { app.link.wifi.wiredRoute(InetAddresses.parseNumericAddress(configured)) }.getOrNull() else null
        val bound=route?.takeIf{cable==0 && wired==null}
        val addr=when {
            cable!=0 -> InetAddresses.parseNumericAddress("127.0.0.1")
            wired!=null -> wired.host
            bound!=null -> bound.host
            else -> error("Waiting for Wi-Fi Direct, Ethernet or USB tethering.")
        }
        val port=if(cable!=0)cable else 43892
        require(cable!=0 || localAddress(addr)){"Enter a local desktop IP address."}
        val key=listOf(pc.id,pc.pin,pc.discoveryKey,addr,port,bound,wired)
        if(key!=connection){
            reset()
            val sockets = when {
                bound != null -> app.link.wifi.sockets(bound)
                wired != null -> app.link.wifi.wiredSockets(wired)
                else -> javax.net.SocketFactory.getDefault() // Loopback endpoint of the USB accessory.
            }
            val path = when {
                bound != null -> DiagnosticRoute("Wi-Fi Direct HTTPS",bound.iface,bound.mhz.takeIf { it > 0 } ?: app.link.wifi.frequency.takeIf { it > 0 })
                wired != null -> DiagnosticRoute("Wired HTTPS",wired.iface)
                else -> DiagnosticRoute("USB accessory")
            }
            current=FileEndpoint(pc,addr,port,BridgeSecurity.client(pc.pin,sockets),wired?.iface,path)
            connection=key
        }
        return requireNotNull(current)
    }
    suspend fun poll(p:Prefs) {
        try {
            val api=endpoint(p)
            val snapshot=wire.decodeFromJsonElement<FileInbox>(api.post("poll",obj("maxFiles" to p.fileLimit,"queueConditions" to app.desktopQueueConditions(api.wiredInterface?.let(app.link.wifi::meteredInterface) ?: false))))
            snapshot.offer?.let { checkManifest(it.files,p.fileLimit);UUID.fromString(it.id) }
            if(current===api){inbox.value=snapshot;status.value="Connected to "+api.peer.name}
        } catch(e:CancellationException){throw e}
        catch(e:Exception){reset();status.value=e.localizedMessage?.take(150) ?: "Desktop unavailable"}
    }
}

class FileEndpoint internal constructor(val peer:Peer, address:InetAddress, port:Int, base:OkHttpClient, val wiredInterface:String?, internal val path:DiagnosticRoute) {
    constructor(peer:Peer,address:InetAddress,port:Int,base:OkHttpClient,wiredInterface:String?=null) :
        this(peer,address,port,base,wiredInterface,DiagnosticRoute(if(wiredInterface==null)"HTTPS" else "Wired HTTPS",wiredInterface.orEmpty()))
    constructor(peer:Peer,address:InetAddress,port:Int) : this(peer,address,port,BridgeSecurity.client(peer.pin))
    private val http=base.newBuilder().retryOnConnectionFailure(false).readTimeout(2,TimeUnit.MINUTES)
        .writeTimeout(2,TimeUnit.MINUTES)
        .eventListenerFactory { call ->
            val meter = call.request().tag(TransferProbe::class.java)
            if (meter == null || path.name == "USB accessory") EventListener.NONE else object : EventListener() {
                private var watched: Closeable? = null
                override fun connectionAcquired(call: Call, connection: Connection) { watched = meter.attach(connection.socket()) }
                override fun connectionReleased(call: Call, connection: Connection) { watched?.close(); watched = null }
            }
        }.build()
    private val url=HttpUrl.Builder().scheme("https").host(requireNotNull(address.hostAddress)).port(port).build()
    private val auth="Bearer "+b64(ShareKeys.mac(ShareKeys.raw(peer.discoveryKey),"enhanced desktop access"))
    fun close(){http.dispatcher.cancelAll();http.connectionPool.evictAll()}
    private fun request(path:String)=Request.Builder().url(requireNotNull(url.resolve("/"+path))).header("Authorization",auth)
    private suspend fun <T> execute(request:Request, read:(ResponseBody)->T):T=suspendCancellableCoroutine { continuation->
        val call=http.newCall(request)
        continuation.invokeOnCancellation {call.cancel()}
        call.enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException){continuation.resumeWithException(e)}
            override fun onResponse(call:Call,response:Response) {
                try {
                    val result=response.use {
                        if(!it.isSuccessful)throw IOException(if(it.code==403)"Desktop pairing was declined." else
                            it.peekBody(180).string().ifBlank{"Desktop declined the transfer."})
                        read(it.body)
                    }
                    continuation.resume(result)
                } catch(e:Exception){continuation.resumeWithException(e)}
            }
        })
    }
    suspend fun post(path:String,data:JsonObject):JsonObject {
        val body=data.toString().toRequestBody("application/json".toMediaType())
        return execute(request(path).post(body).build()){r->
            require(r.contentLength() in 2..MANIFEST_BYTES.toLong())
            wire.parseToJsonElement(r.string()).jsonObject
        }
    }
    // The desktop remembers the result, so retrying the acknowledgment cannot create another copy.
    private suspend fun acknowledge(path:String,id:String,probe:TransferProbe?) {
        val data=obj("id" to id)
        try { post(path,data) }
        catch(first:IOException) { delay(300); probe?.retry("Delivery acknowledgment"); post(path,data) }
    }
    private suspend fun abandon(id:String) {
        withContext(NonCancellable){withTimeoutOrNull(2500){runCatching{post("cancel",obj("id" to id))}}}
    }
    private class BatchProgress(val report:(Long)->Unit) {
        private var done=0L
        @Synchronized fun add(bytes:Int){done+=bytes;report(done)}
    }
    private suspend fun transferFiles(count:Int,block:suspend(Int)->Unit)=coroutineScope {
        val lanes=Semaphore(4)
        (0 until count).map{index->async{lanes.withPermit{block(index)}}}.awaitAll()
    }
    suspend fun upload(files:List<ShareSource>,target:String,progress:(Long)->Unit,sync:JsonObject?=null,probe:TransferProbe?=null) {
        val metadata=files.map{it.meta}
        val id=post("offer",obj("target" to target,"files" to wire.encodeToJsonElement(metadata),"sync" to sync)).s("id")
        UUID.fromString(id)
        val done=BatchProgress(progress)
        try {
            transferFiles(files.size){index->
                val file=files[index]
                val body=object:RequestBody(){
                    override fun contentType()="application/octet-stream".toMediaType()
                    override fun contentLength()=file.meta.size
                    override fun isOneShot()=true
                    override fun writeTo(sink:BufferedSink){
                        try { file.open().use{src->
                            val buf=ByteArray(128*1024);var left=file.meta.size
                            while(left>0){val n=src.readPayload(buf,minOf(left,buf.size.toLong()).toInt(),probe)
                                if(n<=0)throw EOFException("Source file changed")
                                sink.write(buf,0,n);left-=n;done.add(n)}
                            if(src.read()!=-1)throw IOException("Source file changed")
                        } } catch(e:RuntimeException){throw IOException("Cannot read the selected document",e)}
                    }
                }
                execute(request("file/$id/$index").tag(TransferProbe::class.java,probe).put(body).build()){}
            }
            acknowledge("commit",id,probe)
            if(target!="desktop")while(true){
                val result=post("status",obj("id" to id))
                when(result.s("state")){
                    "saved"->break
                    "pending"->delay(1200)
                    else->error(result.s("message").ifBlank{"Delivery stopped"})
                }
            }
        } catch(e:Throwable){
            abandon(id)
            throw e
        }
    }
    suspend fun download(app:SharingApplication,offer:FileOffer,progress:(Long)->Unit,allowed:()->Boolean) = download(app,offer,progress,null,allowed)
    suspend fun download(app:SharingApplication,offer:FileOffer,progress:(Long)->Unit,probe:TransferProbe?,allowed:()->Boolean) {
        checkManifest(offer.files,app.loadedPrefs().fileLimit)
        require(offer.files.all{it.hash.matches(Regex("[a-f0-9]{64}"))})
        checkReceiveSpace(app.prefs.value.transferPolicy,offer.files.sumOf{it.size})
        val done=BatchProgress(progress)
        // Each stream has its own pending MediaStore row. Publish only after all streams verify.
        val downloads=offer.files.map{ShareDownloads(app,listOf(it),probe=probe)}
        var saved=false
        try {
            transferFiles(offer.files.size){index->
                val f=offer.files[index];val dest=downloads[index]
                execute(request("file/"+offer.id+"/"+index).tag(TransferProbe::class.java,probe).get().build()){body->
                    require(body.contentLength()==f.size)
                    val input=body.byteStream();val buf=ByteArray(128*1024)
                    var left=f.size
                    while(left>0){val n=input.read(buf,0,minOf(left,buf.size.toLong()).toInt())
                        if(n<=0)throw EOFException("Transfer interrupted")
                        dest.write(buf,n);left-=n;done.add(n)}
                    dest.finish(f.hash)
                }
            }
            check(allowed()){"Receiving permission was withdrawn"}
            withContext(Dispatchers.IO){downloads.forEach{it.commit()}}
            saved=true
            acknowledge("receipt",offer.id,probe)
        } catch(e:Throwable){
            if(!saved)abandon(offer.id)
            throw e
        } finally {withContext(NonCancellable+Dispatchers.IO){downloads.forEach{it.close()}}}
    }
}
