package dev.localworkbench.phonebridge

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Doc
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.io.InputStream
import java.security.MessageDigest

/** The persisted tree grant and paired desktop are chosen together by the phone owner. */
class FileFolderSync:Service() {
    companion object {
        fun resume(app:SharingApplication,p:Prefs) {
            if(p.enhancedFiles && p.syncTree.isNotEmpty() && p.syncDesktop==p.filePeer?.id && app.ownsShareDiscovery)
                runCatching{app.startForegroundService(Intent(app,FileFolderSync::class.java))}
        }
    }
    private val app get()=application as SharingApplication
    private data class Entry(val id:String,val name:String,val mime:String,val size:Long,val modified:Long)
    private data class Cached(val size:Long,val modified:Long,val meta:FileMeta)
    private val cache=mutableMapOf<String,Cached>()
    private var worker:Job?=null
    private val notices get()=getSystemService(NotificationManager::class.java)
    private fun notification(message:String):Notification {
        val open=PendingIntent.getActivity(this,130,Intent(this,ShareExperienceActivity::class.java)
            .putExtra(ShareExperienceActivity.OPEN_SETTINGS,true),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this,"folder-sync").setSmallIcon(dev.localworkbench.sharing.R.drawable.share_folder)
            .setContentTitle("PhoneBridge folder sync").setContentText(message).setOngoing(true)
            .setOnlyAlertOnce(true).setContentIntent(open).build()
    }
    override fun onCreate(){
        super.onCreate()
        notices.createNotificationChannel(NotificationChannel("folder-sync","Folder sync",NotificationManager.IMPORTANCE_LOW))
        startForeground(130,notification("Waiting for the desktop"),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        worker=app.scope.launch {
            app.settings.flow.map { p->Triple(p.enhancedFiles,p.syncTree,p.filePeer?.id.takeIf{it==p.syncDesktop}) }
                .distinctUntilChanged().collectLatest { (enabled,tree,pc)->
                    cache.clear()
                    if(!enabled || tree.isEmpty() || pc==null){stopSelf();return@collectLatest}
                    while(isActive) {
                        try {
                            val prefs=app.loadedPrefs()
                            val api=app.enhanced.endpoint(prefs)
                            sync(Uri.parse(tree),api)
                            notices.notify(130,notification("Up to date · "+api.peer.name))
                        } catch(e:CancellationException){throw e}
                        catch(e:Exception){notices.notify(130,notification(e.message?.take(100) ?: "Waiting to retry"))}
                        delay(30_000)
                    }
                }
        }
    }

    private suspend fun sync(tree:Uri,api:FileEndpoint) {
        val treeId=MessageDigest.getInstance("SHA-256").digest(tree.toString().toByteArray()).hexShare()
        val folders=ArrayDeque<Pair<String,String>>()
        val seen=mutableSetOf<String>()
        folders.add(DocumentsContract.getTreeDocumentId(tree) to "")
        while(folders.isNotEmpty()){
            val (dir,prefix)=folders.removeFirst()
            if(!seen.add(dir))continue
            val rows=withContext(Dispatchers.IO){
                val children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,dir)
                requireNotNull(contentResolver.query(children,arrayOf(Doc.COLUMN_DOCUMENT_ID,Doc.COLUMN_DISPLAY_NAME,Doc.COLUMN_MIME_TYPE,Doc.COLUMN_SIZE,Doc.COLUMN_LAST_MODIFIED),null,null,null))
                    .use{c->buildList{while(c.moveToNext())add(Entry(c.getString(0),c.getString(1),c.getString(2),if(c.isNull(3))-1 else c.getLong(3),c.getLong(4)))}}
            }
            for((id,name,mime,size,modified) in rows){
                currentCoroutineContext().ensureActive()
                require(name.isNotEmpty() && name!="." && name!=".." && '/' !in name && '\\' !in name){"Unsupported sync filename"}
                val path=prefix+name
                if(mime==Doc.MIME_TYPE_DIR){folders.add(id to "$path/");continue}
                val uri=DocumentsContract.buildDocumentUriUsingTree(tree,id)
                val reader:()->InputStream={requireNotNull(contentResolver.openInputStream(uri))}
                val cached=cache[id]?.takeIf{modified>0 && it.size==size && it.modified==modified && it.meta.name==name}
                val meta=cached?.meta ?: withContext(Dispatchers.IO){
                    val sha=MessageDigest.getInstance("SHA-256");val buf=ByteArray(256*1024);var bytes=0L
                    reader().use{stream->while(true){
                        currentCoroutineContext().ensureActive();val n=stream.read(buf);if(n<0)break
                        bytes+=n;require(bytes<=SHARE_MAX_BYTES);sha.update(buf,0,n)
                    }}
                    FileMeta(name,bytes,mime,sha.digest().hexShare())
                }.also{if(modified>0 && size==it.size)cache[id]=Cached(size,modified,it)}
                val match=api.post("sync/check",obj("tree" to treeId,"path" to path,"size" to meta.size,"hash" to meta.hash))
                if(match.b("matches"))continue
                val prefs=app.loadedPrefs()
                check(prefs.enhancedFiles && prefs.syncTree==tree.toString() && prefs.syncDesktop==api.peer.id)
                if(prefs.verifySending)check(app.transferApproval.verify("Verify folder sync","Send "+name+" to "+api.peer.name,
                    "sync/"+api.peer.id+"/"+meta.hash,fromNotification=true)){"Waiting for transfer approval"}
                notices.notify(130,notification("Syncing "+name))
                api.upload(listOf(ShareSource(meta,null,reader)),"desktop",{},obj("tree" to treeId,"paths" to ids(listOf(path))))
            }
        }
    }
    override fun onStartCommand(intent:Intent?,flags:Int,id:Int)=START_STICKY
    override fun onDestroy(){worker?.cancel();super.onDestroy()}
    override fun onBind(intent:Intent?):IBinder?=null
}
