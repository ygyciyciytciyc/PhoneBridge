package dev.localworkbench.phonebridge

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable

@Serializable data class Peer(val id: String, val name: String, val host: String, val port: Int, val pin: String,
    val discoveryKey: String = "", val groupName:String = "", val groupPassphrase:String = "") {
    val discoveryId get() = "pc/" + id
}
enum class BluetoothDiscovery(val label: String) {
    OFF("Off"), OPEN("While Share is open"), BACKGROUND("Also in the background")
}
@Serializable data class Prefs(val peers: List<Peer> = emptyList(), val active: String = "", val enabled: Boolean = false,
    val desktopMode: Boolean = false, val contacts: Boolean = false, val history: Boolean = false,
    val ringtones: Boolean = false, val calls: Boolean = false, val quiet: Boolean = false,
    val notifications: Boolean = false, val voip: Boolean = false, val accessibility: Boolean = false, val carrierVideo:Boolean=false,
    val telecomFallback:Boolean=false, val desktopContactEdits:Boolean=false, val desktopSmsDrafts:Boolean=false,
    val notificationApps: Set<String> = emptySet(), val priority: Set<String> = emptySet(),
    val associations: Map<String, String> = emptyMap(), val zenId: String = "",
    val shareName:String = "", val shareContacts:List<ShareContact> = emptyList(),
    val neverSave:Set<String> = emptySet(), val hideSavePrompt:Boolean = false,
    val verifySending:Boolean=false, val verifyReceiving:Boolean=false,
    val bluetoothDiscovery:BluetoothDiscovery=BluetoothDiscovery.OPEN,
    val backgroundFiles:Boolean=false, val verifyBackgroundFiles:Boolean=false,
    val phoneFileTransport: PhoneFileTransport = PhoneFileTransport.DIRECT,
    val internetFileHandoff:Boolean=true, val mobileFiles:MobileFiles=MobileFiles.ASK,
    val fileRoutes: Map<String,String> = emptyMap(), val skipIdenticalFiles:Boolean = true,
    val personal: PersonalPrefs = PersonalPrefs(), val maxFiles:Int = SHARE_DEFAULT_FILES,
    val enhancedFiles:Boolean=false, val fileDesktop:String="", val fileAddresses:Map<String,String> = emptyMap(),
    val recordBackupPeers: Map<String,String> = emptyMap(), val recordRestorePeers: Map<String,String> = emptyMap(),
    val syncTree:String="", val syncDesktop:String="", val transferPolicy:TransferPolicy=TransferPolicy()) {
    val filePeer get() = peers.find { it.id == fileDesktop } ?: if(fileDesktop.isEmpty()) peer ?: peers.singleOrNull() else null
    val fileLimit get() = maxFiles.takeIf { it in 1..SHARE_MAX_FILES } ?: SHARE_DEFAULT_FILES
    val peer get() = peers.find { it.id == active }
    val hasSharePeers get() = shareContacts.isNotEmpty() || peers.any { it.discoveryKey.isNotEmpty() }
}
private val Context.settingsStore by preferencesDataStore("phonebridge")
class Settings(private val ctx: Context) {
    private val key = stringPreferencesKey("settings.v1")
    private fun read(p: Preferences) = p[key]?.let { wire.decodeFromString<Prefs>(it) } ?: Prefs()
    val flow = ctx.settingsStore.data.map(::read)
    suspend fun edit(transform: (Prefs) -> Prefs) {
        ctx.settingsStore.edit { it[key] = wire.encodeToString(transform(read(it))) }
    }
}
