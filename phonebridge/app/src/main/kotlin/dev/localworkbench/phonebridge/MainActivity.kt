package dev.localworkbench.phonebridge

import android.Manifest.permission.*
import android.app.role.RoleManager
import android.content.*
import android.os.Bundle
import androidx.activity.*
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import kotlinx.coroutines.launch

class MainActivity: ComponentActivity() {
    val app get()=application as Bridge
    val nfc by lazy { ShareNfc(this) }
    var sharePermissionTick by mutableIntStateOf(0); private set
    fun openSharing(settings: Boolean = false) {
        startActivity(Intent(this, ShareExperienceActivity::class.java).putExtra(ShareExperienceActivity.OPEN_SETTINGS, settings))
    }
    fun sharingPermissions() { if(android.os.Build.VERSION.SDK_INT>=37)permissions(NEARBY_WIFI_DEVICES,"android.permission.ACCESS_LOCAL_NETWORK") else permissions(NEARBY_WIFI_DEVICES) }
    var dashboardVisible by mutableStateOf(false); private set
    var showScreenPage by mutableStateOf(false)
    private var screenPeer = ""
    private var screenAudio = false
    private var screenInput = false
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val peer = screenPeer
        screenPeer = ""
        val grant = result.data
        if (result.resultCode == RESULT_OK && grant != null && peer.isNotEmpty() && app.prefs.value.peer?.id == peer) {
            runCatching { startForegroundService(Intent(this, ScreenShareService::class.java)
                .putExtra("grant", grant).putExtra("peer", peer).putExtra("audio", screenAudio).putExtra("input", screenInput)) }
                .onFailure { app.screenState.value = ScreenState(message = "Open PhoneBridge and start sharing again.") }
        }
    }
    fun requestScreen(audio: Boolean, input: Boolean) {
        val peer = app.prefs.value.peer ?: return
        if (app.link.wifi.route == null || !app.prefs.value.enabled || app.screenState.value.active) return
        screenPeer = peer.id
        screenInput = input && app.screenInput.value != null
        screenAudio = audio && app.hasPermission(RECORD_AUDIO)
        val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        projection.launch(manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()))
    }
    var invitation by mutableStateOf<Invitation?>(null); private set
    var invitationError by mutableStateOf(false); private set
    private val permits=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        sharePermissionTick++; app.sharing.refresh(); app.status.phonePermission(); app.sync.watch(); app.refresh()
        if (it[READ_CONTACTS] == true) app.sync.request("contacts",true)
    }
    private val system=registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { app.refresh(); app.sync.watch() }
    fun permissions(vararg names:String) { permits.launch(names.filterNot { app.permissions.has(it) }.toTypedArray()) }
    fun screenRole() {
        val r=getSystemService(RoleManager::class.java)
        if(r.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) system.launch(r.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
    }
    fun settings(action:String) { runCatching { system.launch(Intent(action)) }.onFailure { app.notice.value="This settings page is unavailable." } }
    fun acceptInvite(i:Invitation) { app.pair(i); if(app.permissions.network) invitation=null }
    fun dismissInvite() { invitation=null; invitationError=false }
    private fun consume(i:Intent?) {
        if (i?.action == "dev.localworkbench.phonebridge.SCREEN") { showScreenPage = true; i.action = null }
        if(i?.action in setOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE) && i!=null) {
            runCatching {
                val target = Intent(this, ShareExperienceActivity::class.java)
                ShareSelection.read(this, i).applyTo(target, i.type)
                startActivity(target)
            }
                .onFailure { app.notice.value=(it as? FileCountExceeded)?.message ?: "The sending app must grant read access to these files." }
            i.action=null
            return
        }
        val data=i?.dataString?:return
        if(i.action==Intent.ACTION_VIEW && i.data?.host=="location") { startActivity(Intent(this,ShareExperienceActivity::class.java).setAction(Intent.ACTION_VIEW).setData(i.data));i.data=null;return }
        if(i.action==Intent.ACTION_VIEW) runCatching { Invitation.parse(data) }.onSuccess { invitation=it }.onFailure { invitationError=true }
        i.data=null
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        screenPeer = savedInstanceState?.getString("screenPeer").orEmpty()
        screenAudio = savedInstanceState?.getBoolean("screenAudio") == true
        screenInput = savedInstanceState?.getBoolean("screenInput") == true
        enableEdgeToEdge(statusBarStyle=SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),navigationBarStyle=SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        consume(intent); setContent { PhoneBridgeDashboard(this) }
    }
    override fun onNewIntent(intent:Intent) { super.onNewIntent(intent); setIntent(intent); consume(intent) }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screenPeer", screenPeer)
        outState.putBoolean("screenAudio", screenAudio)
        outState.putBoolean("screenInput", screenInput)
    }
    override fun onResume() { super.onResume(); app.transferApproval.resumed(this);dashboardVisible=true; app.refresh(); if(!app.link.authenticated)app.recover() }
    override fun onStop() {app.transferApproval.stopped(this);super.onStop()}
    override fun onPause() { if(app.transferApproval.isResumed(this))app.sharing.setVisible(false,false);app.transferApproval.paused(this);dashboardVisible=false;nfc.update(0);super.onPause() }
}
