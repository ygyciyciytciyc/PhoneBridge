package dev.localworkbench.phonebridge

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.DragEvent
import android.view.DragAndDropPermissions
import androidx.activity.*
import kotlinx.coroutines.launch
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*

class ShareExperienceActivity : ComponentActivity() {
    companion object { const val OPEN_SETTINGS = "dev.localworkbench.phonebridge.OPEN_SHARE_SETTINGS" }
    var personalPage by mutableStateOf<PersonalMode?>(null)
    var settingsRequested by mutableStateOf(false)
    var transfersRequested by mutableStateOf(false)
    val app get() = application as SharingApplication
    val nfc by lazy { ShareNfc(this) }
    var resumed by mutableStateOf(false); private set
    var started by mutableStateOf(false); private set
    var accessVersion by mutableIntStateOf(0); private set
    var invitation by mutableStateOf<Invitation?>(null)
    private var dropGrant:DragAndDropPermissions?=null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { result ->
        if (result.isNotEmpty()) app.sharing.select(result)
    }
    private val access = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        accessVersion++
        app.sharing.refresh()
        app.refresh()
        if (!app.link.authenticated) app.recover()
    }
    fun pick(mime: String = "*/*") { picker.launch(arrayOf(mime)) }
    private var folderPeer = ""
    private var folderPin = ""
    private var folderEditing = false
    private val folderPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pc = app.prefs.value.peers.find { it.id == folderPeer && it.pin == folderPin }
        val data = result.data
        val uri = data?.data
        if (result.resultCode == RESULT_OK && pc != null && uri != null)
            app.desktopFolder.select(pc, uri, data.flags, folderEditing)
        folderPeer = ""; folderPin = ""
    }
    fun chooseDesktopFolder(pc: Peer, edit: Boolean) {
        folderPeer = pc.id; folderPin = pc.pin; folderEditing = edit
        folderPicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (edit) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)))
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("folderPeer", folderPeer); outState.putString("folderPin", folderPin)
        outState.putBoolean("folderEditing", folderEditing)
    }
    private val syncPicker=registerForActivityResult(ActivityResultContracts.OpenDocumentTree()){tree->
        val pc=app.prefs.value.filePeer
        if(tree!=null && pc!=null && app.prefs.value.enhancedFiles)app.scope.launch {
            runCatching {
                contentResolver.takePersistableUriPermission(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION)
                app.settings.edit{it.copy(syncTree=tree.toString(),syncDesktop=pc.id)}
                startForegroundService(Intent(this@ShareExperienceActivity,FileFolderSync::class.java))
            }.onFailure{app.notice.value="Could not start sync for the selected folder."}
        }
    }
    fun chooseSyncFolder(){syncPicker.launch(null)}
    fun stopSync(){
        val p=app.prefs.value
        stopService(Intent(this,FileFolderSync::class.java))
        app.set{it.copy(syncTree="",syncDesktop="")}
        if(p.syncTree.isNotEmpty() && p.syncTree !in p.fileRoutes.values && p.syncTree != app.desktopFolder.grant.value?.tree?.toString())
            runCatching{contentResolver.releasePersistableUriPermission(android.net.Uri.parse(p.syncTree),Intent.FLAG_GRANT_READ_URI_PERMISSION)}
    }
    fun requestNearby() {
        val names = mutableListOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT >= 37) names.add("android.permission.ACCESS_LOCAL_NETWORK")
        access.launch(names.filterNot(app::hasPermission).toTypedArray())
    }
    fun requestDiscovery(mode: BluetoothDiscovery) {
        val needed = (listOf(Manifest.permission.NEARBY_WIFI_DEVICES) +
            (if (Build.VERSION.SDK_INT >= 37) listOf("android.permission.ACCESS_LOCAL_NETWORK") else emptyList()) +
            (if (mode != BluetoothDiscovery.OFF) BluetoothFileRadio.permissions else emptyList()) +
            (if (mode == BluetoothDiscovery.BACKGROUND) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()))
            .filterNot(app::hasPermission)
        if (needed.isNotEmpty()) access.launch(needed.toTypedArray())
    }
    fun requestFileAccess(background:Boolean) {
        val names=BluetoothFileRadio.permissions + if(background)listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        val missing=names.filterNot(app::hasPermission)
        if(missing.isNotEmpty())access.launch(missing.toTypedArray())
    }
    fun requestLocation() { access.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.POST_NOTIFICATIONS)) }
    private fun consume(i: Intent) {
        if(i.getBooleanExtra("dev.localworkbench.phonebridge.share.CONSUMED",false))return
        if(i.action=="dev.localworkbench.phonebridge.TRANSFERS")transfersRequested=true
        if(i.getStringExtra("personalPage")=="LOCATION")personalPage=PersonalMode.LOCATION
        if (i.getBooleanExtra(OPEN_SETTINGS, false)) { settingsRequested=true; i.removeExtra(OPEN_SETTINGS) }
        when (i.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> runCatching { ShareSelection.read(this, i) }
                .onSuccess {
                    val text=it.text.orEmpty()
                    val live=if(it.uris.isEmpty())LocationInvitation.from(text) else null
                    val pin=if(it.uris.isEmpty())MapPin.from(text) else null
                    when {
                        live!=null->{app.personal.incomingLink.value=live;personalPage=PersonalMode.LOCATION}
                        pin!=null->{app.personal.pin.value=pin;personalPage=PersonalMode.LOCATION}
                        else->app.sharing.select(it.uris,it.text)
                    }
                }
                .onFailure { app.notice.value = (it as? FileCountExceeded)?.message ?: "The sending app must grant access to the selected files." }
            Intent.ACTION_VIEW -> if(i.data?.host=="location") { LocationInvitation.from(i.dataString.orEmpty())?.let { app.personal.incomingLink.value=it;personalPage=PersonalMode.LOCATION } }
            else runCatching { Invitation.parse(i.dataString.orEmpty()) }.onSuccess { invitation = it }
                .onFailure { app.notice.value = "This pairing invitation is invalid." }
        }
        // Preserve the launch action and URI for Android task and activity matching.
        i.putExtra("dev.localworkbench.phonebridge.share.CONSUMED",true)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        folderPeer = savedInstanceState?.getString("folderPeer").orEmpty()
        folderPin = savedInstanceState?.getString("folderPin").orEmpty()
        folderEditing = savedInstanceState?.getBoolean("folderEditing") == true
        enableEdgeToEdge(statusBarStyle=SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle=SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        consume(intent)
        setContent { ShareExperience(this) }
        window.decorView.setOnDragListener { _,event ->
            when(event.action){
                DragEvent.ACTION_DRAG_STARTED -> app.prefs.value.enhancedFiles && !app.sharing.ui.value.busy
                DragEvent.ACTION_DROP -> {
                    val clip=event.clipData
                    if(clip==null || clip.itemCount !in 1..app.prefs.value.fileLimit || app.sharing.ui.value.busy) false
                    else {
                        val uris=(0 until clip.itemCount).mapNotNull{clip.getItemAt(it).uri?.takeIf{u->u.scheme=="content"}}
                        val grant=if(uris.size==clip.itemCount)requestDragAndDropPermissions(event) else null
                        if(grant==null)false else {
                            dropGrant?.release();dropGrant=grant;app.sharing.select(uris);true
                        }
                    }
                }
                else -> true
            }
        }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); consume(intent) }
    override fun onStart() { super.onStart();started=true }
    override fun onResume() {
        super.onResume(); resumed = true; app.transferApproval.resumed(this)
        app.scope.launch {
            val p=app.loadedPrefs()
            if(resumed)FileFolderSync.resume(app,p)
        }
        if (!app.link.authenticated) app.recover()
    }
    override fun onWindowFocusChanged(hasFocus:Boolean) { super.onWindowFocusChanged(hasFocus); app.personal.clip.focus(hasFocus && resumed) }
    override fun onPause() {
        app.personal.clip.focus(false);app.personal.screen(null)
        resumed = false
        if (app.transferApproval.isResumed(this)) app.sharing.setVisible(false,false)
        app.transferApproval.paused(this); nfc.update(0); super.onPause()
    }
    override fun onStop() { started=false;app.transferApproval.stopped(this); super.onStop() }
}
