package dev.localworkbench.phonebridge

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.net.Uri
import android.os.StatFs
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@Serializable enum class QueueDestination { PHONE, DESKTOP, RELAY }
@Serializable data class QueueTarget(val kind:QueueDestination, val id:String, val name:String,
                                    val desktop:String="", val pin:String="") {
    fun trusted(p:Prefs) = when(kind) {
        QueueDestination.PHONE -> p.shareContacts.any { it.key==id }
        else -> p.peers.any { it.id==desktop && it.pin==pin }
    }
}
@Serializable data class QueuedTransfer(
    val id:String, val target:QueueTarget, val title:String, val bytes:Long, val created:Long,
    val priority:QueuePriority, val timing:QueueTiming, val at:Long=0,
    val retryAt:Long=0, val attempts:Int=0, val review:String="", val started:Boolean=false, val deliveryAttempts:Int=0
) {
    fun due(now:Long,policy:TransferPolicy):Long {
        val earliest=maxOf(now,retryAt,if(timing==QueueTiming.AT)at else 0L)
        return if(timing==QueueTiming.OVERNIGHT)policy.nextWindow(earliest) else earliest
    }
}
internal val queueOrder=compareByDescending<QueuedTransfer>{it.priority.ordinal}.thenBy{it.created}.thenBy{it.id}
internal data class QueueResult(val delivered:Boolean=false,val reason:String="",val review:Boolean=false,val attempted:Boolean=false)

/** Each visible directory contains a committed manifest and immutable, private payloads.
 * Job state is replaced independently, so changing a priority never rewrites file data. */
class TransferQueue(private val app:SharingApplication) {
    private val root=File(app.noBackupFilesDir,"transfer-queue")
    private val scheduler=app.getSystemService(JobScheduler::class.java)
    private val lock=Mutex()
    private val loaded=CompletableDeferred<Unit>()
    val rows=MutableStateFlow<List<QueuedTransfer>>(emptyList())
    val reasons=MutableStateFlow<Map<String,String>>(emptyMap())
    val active=MutableStateFlow("")
    val staging=MutableStateFlow(0)
    internal var serviceRunning=false
    internal fun beginService(){serviceRunning=true;scheduledFor=0}
    private var scheduledFor=0L
    private var runner:Job?=null
    private var attempt:Deferred<QueueResult>?=null
    private var cancelled=""
    private val waiting=60_000L

    init {
        app.scope.launch {
            val restored=withContext(Dispatchers.IO) {
                root.mkdirs()
                root.listFiles().orEmpty().mapNotNull { dir->
                    if(dir.name.startsWith(".")){dir.deleteRecursively();return@mapNotNull null}
                    runCatching {
                        val item=wire.decodeFromString<QueuedTransfer>(AtomicFile(File(dir,"job")).readFully().decodeToString())
                        require(item.id==dir.name)
                        if(item.started) item.copy(started=false,review="Delivery was interrupted. Check the receiver before retrying.").also(::write)
                        else item
                    }.getOrNull()
                }
            }
            rows.value=restored.sortedWith(queueOrder)
            loaded.complete(Unit)
            schedule()
        }
    }

    private fun write(row:QueuedTransfer) {
        val atomic=AtomicFile(File(File(root,row.id),"job"))
        val out=atomic.startWrite()
        try {out.write(wire.encodeToString(row).toByteArray());atomic.finishWrite(out)}
        catch(e:Throwable){atomic.failWrite(out);throw e}
    }
    private fun replace(row:QueuedTransfer) {
        write(row)
        rows.value=(rows.value.filterNot{it.id==row.id}+row).sortedWith(queueOrder)
    }
    private fun retire(id:String) {
        val dir=File(root,id)
        val old=File(root,".removed-$id")
        check(dir.renameTo(old)){"Could not remove the queued transfer"}
        rows.value=rows.value.filterNot{it.id==id}
        reasons.value=reasons.value-id
        app.scope.launch(Dispatchers.IO){old.deleteRecursively()}
    }

    suspend fun enqueue(target:QueueTarget, priority:QueuePriority, timing:QueueTiming, at:Long,
                        uris:List<Uri>, selected:List<ShareSource> = emptyList()):String {
        loaded.await()
        val prefs=app.loadedPrefs()
        require(target.trusted(prefs)){"Choose a saved device"}
        require(timing!=QueueTiming.AT || at>0){"Choose a date and time"}
        require(uris.isNotEmpty() xor selected.isNotEmpty()){"Choose files to queue"}
        val id=UUID.randomUUID().toString()
        val dir=File(root,".preparing-$id")
        staging.value++
        try {
            val row=withContext(Dispatchers.IO){
                val reserve=prefs.transferPolicy.reserveMiB*MIB
                val files=if(uris.isNotEmpty())stageShares(app,uris,null,dir,reserveBytes=reserve)
                else {
                    checkManifest(selected.map{it.meta},prefs.fileLimit)
                    check(dir.mkdirs())
                    selected.mapIndexed{index,source->
                        val dest=File(dir,index.toString())
                        // Classic selections already have an immutable private copy on the same volume.
                        if(source.file==null || runCatching{android.system.Os.link(source.file.path,dest.path)}.isFailure){
                            check(StatFs(root.path).availableBytes-source.meta.size>=reserve){"More storage is needed to queue these files"}
                            val hash=MessageDigest.getInstance("SHA-256")
                            source.open().use {input->dest.outputStream().use {output->
                                val buffer=ByteArray(128*1024)
                                var left=source.meta.size
                                while(left>0){
                                    currentCoroutineContext().ensureActive()
                                    val n=input.read(buffer,0,minOf(left,buffer.size.toLong()).toInt())
                                    check(n>0){"Selected file changed"}
                                    output.write(buffer,0,n);hash.update(buffer,0,n);left-=n
                                }
                                check(input.read()==-1 && hash.digest().hexShare()==source.meta.hash){"Selected file changed"}
                            }}
                        }
                        ShareSource(source.meta,dest)
                    }
                }
                val manifest=files.map{it.meta}
                File(dir,"manifest").writeText(wire.encodeToString(manifest))
                val title=if(files.size==1)manifest.first().name else "${manifest.first().name} + ${files.size-1} more"
                val item=QueuedTransfer(id,target,title,manifest.sumOf{it.size},System.currentTimeMillis(),priority,timing,at)
                File(dir,"job").writeText(wire.encodeToString(item))
                check(dir.renameTo(File(root,id))){"Could not save the transfer"}
                item
            }
            rows.value=(rows.value+row).sortedWith(queueOrder)
            schedule()
            return id
        } finally {
            withContext(NonCancellable+Dispatchers.IO){dir.deleteRecursively()}
            staging.value--
        }
    }

    fun edit(id:String,priority:QueuePriority,timing:QueueTiming,at:Long) {
        rows.value.find{it.id==id && active.value!=id}?.let{
            replace(it.copy(priority=priority,timing=timing,at=at,retryAt=0))
            schedule()
        }
    }
    fun retry(id:String) {
        rows.value.find{it.id==id && active.value!=id}?.let{
            replace(it.copy(review="",retryAt=0,attempts=0));schedule()
        }
    }
    fun remove(id:String) {
        if(rows.value.none{it.id==id})return
        if(active.value==id){cancelled=id;attempt?.cancel()}else retire(id)
        schedule()
    }
    internal fun policyChanged() {
        rows.value.filter{it.id!=active.value && it.review.isEmpty() && it.retryAt>0}.forEach{replace(it.copy(retryAt=0))}
        reasons.value=emptyMap();schedule()
    }
    internal fun schedule() {
        if(!loaded.isCompleted || serviceRunning)return
        val now=System.currentTimeMillis()
        val next=rows.value.filter{it.review.isEmpty() && it.id!=active.value}.minOfOrNull{it.due(now,app.prefs.value.transferPolicy)}
        if(next==null){
            if(active.value.isEmpty()){scheduler.cancel(JOB);scheduledFor=0}
            return
        }
        val wake=maxOf(next,now+1000)
        if(scheduledFor!=0L && scheduledFor<=wake && scheduler.getPendingJob(JOB)!=null)return
        val job=JobInfo.Builder(JOB,ComponentName(app,TransferQueueJob::class.java))
            .setPersisted(true).setMinimumLatency(wake-now).build()
        if(scheduler.schedule(job)==JobScheduler.RESULT_SUCCESS)scheduledFor=wake
    }

    private fun localHold(row:QueuedTransfer,p:Prefs):String? {
        val share=app.sharing
        val reason=p.transferPolicy.hold(app.transferConditions(share.queuedRouteMetered(row.target,p)),row.bytes)
        if(reason!=null)return reason
        if(row.timing==QueueTiming.OVERNIGHT && p.transferPolicy.nextWindow(System.currentTimeMillis())>System.currentTimeMillis())
            return "Waiting for the overnight window"
        return null
    }
    private suspend fun send(row:QueuedTransfer):QueueResult=coroutineScope {
        val dir=File(root,row.id)
        val files=withContext(Dispatchers.IO) {
            runCatching{
                val manifest=wire.decodeFromString<List<FileMeta>>(File(dir,"manifest").readText())
                checkManifest(manifest,app.prefs.value.fileLimit)
                manifest.mapIndexed{index,f->val path=File(dir,index.toString());check(path.isFile && path.length()==f.size);ShareSource(f,path)}
            }.getOrNull()
        } ?: return@coroutineScope QueueResult(reason="The queued files are unavailable or exceed the file limit",review=true)
        val delivery=async { app.sharing.sendQueued(row,files) }
        while(!delivery.isCompleted) {
            delay(500)
            if(delivery.isCompleted)break
            val p=app.prefs.value
            val hold=if(!row.target.trusted(p))"The receiver is no longer paired" else localHold(row,p)
            if(hold!=null){
                delivery.cancelAndJoin()
                return@coroutineScope QueueResult(reason=hold,review=!row.target.trusted(p))
            }
        }
        delivery.await()
    }

    internal fun wakeForeground(){
        if(loaded.isCompleted && runner==null && rows.value.any{it.review.isEmpty() && it.due(System.currentTimeMillis(),app.prefs.value.transferPolicy)<=System.currentTimeMillis()})
            app.scope.launch {runReady()}
    }
    internal fun stopWork(){runner?.cancel()}
    internal suspend fun runReady() {
        loaded.await();app.loadedPrefs()
        lock.lock()
        runner=currentCoroutineContext()[Job]
        try {
            val seen=mutableSetOf<String>()
            while(true){
                val now=System.currentTimeMillis()
                val prefs=app.prefs.value
                val row=rows.value.firstOrNull{it.id !in seen && it.review.isEmpty() && it.due(now,prefs.transferPolicy)<=now} ?: break
                seen+=row.id
                val hold=when {
                    !row.target.trusted(prefs)->"The receiver is no longer paired"
                    else->localHold(row,prefs) ?: app.sharing.queueUnavailable(row.target,prefs)
                }
                if(hold!=null){
                    reasons.value=reasons.value+(row.id to hold)
                    replace(if(!row.target.trusted(prefs))row.copy(review=hold) else row.copy(retryAt=now+waiting))
                    continue
                }
                active.value=row.id;cancelled="";reasons.value=reasons.value-row.id
                replace(row.copy(started=true))
                try {
                    val result=supervisorScope {
                        val running=async{send(row)};attempt=running
                        try { running.await() } catch(e:CancellationException){
                            if(cancelled==row.id)QueueResult(reason="Cancelled") else throw e
                        }
                    }
                    if(result.delivered || cancelled==row.id)retire(row.id)
                    else {
                        reasons.value=reasons.value+(row.id to result.reason)
                        replace(row.copy(retryAt=System.currentTimeMillis()+waiting*(1L shl row.attempts.coerceAtMost(4)),
                            attempts=(row.attempts+1).coerceAtMost(4),deliveryAttempts=row.deliveryAttempts+(if(result.attempted)1 else 0),review=if(result.review)result.reason else ""))
                    }
                } catch(e:CancellationException){
                    replace(row.copy(retryAt=System.currentTimeMillis()+waiting))
                    throw e
                } catch(e:Exception) {
                    replace(row.copy(review=e.localizedMessage?.take(160) ?: "Check the transfer before retrying"))
                } finally {attempt=null;active.value="";cancelled=""}
            }
        } finally {runner=null;lock.unlock();schedule()}
    }

    internal suspend fun restoreWake(){loaded.await();scheduledFor=0;schedule()}
    companion object { internal const val JOB=43896 }
}

class TransferQueueJob:JobService(){
    private var worker:Job?=null
    private val app get()=application as SharingApplication
    override fun onStartJob(params:JobParameters):Boolean {
        val queue=app.transferQueue
        queue.beginService()
        worker=app.scope.launch(Dispatchers.Main){
            try{queue.runReady()}
            finally{if(isActive){queue.serviceRunning=false;jobFinished(params,false);queue.schedule()}}
        }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean {
        app.transferQueue.serviceRunning=false
        worker?.cancel();app.transferQueue.stopWork();worker=null
        return true
    }
}
