package dev.localworkbench.phonebridge

import android.media.RingtoneManager
import android.net.Uri
import kotlinx.serialization.json.*

class RingtoneSyncManager(private val app:Bridge) {
    suspend fun rows(assets:suspend (Uri,Int,String)->String?):Map<String,JsonObject> {
        val default=RingtoneManager.getActualDefaultRingtoneUri(app,RingtoneManager.TYPE_RINGTONE)
        val uris=mutableListOf("default" to default)
        if(android.os.Build.VERSION.SDK_INT>=37 && app.prefs.value.calls && app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)==android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runCatching { app.getSystemService(android.telecom.TelecomManager::class.java).callCapablePhoneAccounts }.getOrDefault(emptyList()).forEach {
                val sim=app.status.simId(it)
                if(sim!=null) uris += "sim:"+sim to runCatching { RingtoneManager.getRingtoneUriForPhoneAccountHandle(app,it) }.getOrNull()
            }
        }
        if(app.prefs.value.contacts && app.permissions.has(android.Manifest.permission.READ_CONTACTS))
            app.sync.contacts.ringtoneUris().forEach { uris+=it to Uri.parse(it) }
        return uris.associate { (id,u)->
            val content=u?.takeIf { it.scheme=="content" || it.scheme=="android.resource" }
            val hash=content?.let { assets(it,ProtocolManager.BLOB_MAX,"ringtone") }
            id to obj("id" to id,"uri" to u?.toString(),"title" to content?.let {
                runCatching { RingtoneManager.getRingtone(app,it)?.getTitle(app) }.getOrNull() },
                "hash" to hash,"available" to (hash!=null),"reason" to if(u==null && id.startsWith("sim:"))"no_account_override" else if(u==null)"silent" else if(hash==null)"protected_or_unavailable" else null)
        }
    }
}
