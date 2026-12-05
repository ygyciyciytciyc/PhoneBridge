package dev.localworkbench.phonebridge

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Both Android entry points use the same local transfer engine and wire protocol. */
abstract class SharingApplication : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings by lazy { Settings(this) }
    private val firstPreferences = CompletableDeferred<Unit>()
    val prefs: StateFlow<Prefs> by lazy {
        val state = MutableStateFlow(Prefs())
        scope.launch { settings.flow.collect { value ->
            state.value = value
            firstPreferences.complete(Unit)
        } }
        state.asStateFlow()
    }
    suspend fun loadedPrefs(): Prefs {
        val state = prefs
        firstPreferences.await()
        return state.value
    }
    val link by lazy { ConnectionManager(this) }
    val transferQueue by lazy { TransferQueue(this) }
    val sharing by lazy { FileSharing(this) }
    val clipboardHistory by lazy { ClipboardHistory(this) }
    val personal by lazy { PersonalSharing(this) }
    val recordBackups by lazy { RecordBackups(this) }
    val desktopFolder by lazy { DesktopFolder(this) }
    val enhanced by lazy { EnhancedFiles(this) }
    val fileNetworks by lazy { FileNetworkPolicy(this) }
    val transferApproval by lazy { TransferApproval(this) }
    val notice = MutableStateFlow("")
    open val ownsShareDiscovery: Boolean get() = true
    open val personalCallInProgress get() = false
    fun hasPermission(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    val localNetworkAllowed get() = Build.VERSION.SDK_INT < 37 || hasPermission("android.permission.ACCESS_LOCAL_NETWORK")
    fun set(transform: (Prefs) -> Prefs) { scope.launch { settings.edit(transform) } }
    abstract fun pair(i: Invitation)
    abstract fun recover()
    abstract fun refresh()
    abstract fun onAuthenticated()
    abstract fun onLinkLost()
    open fun notificationPolicyChanged() {}
    open fun resetDesktopSync() {}
    abstract fun command(f: Frame, peer: String, gen: Int)
}
