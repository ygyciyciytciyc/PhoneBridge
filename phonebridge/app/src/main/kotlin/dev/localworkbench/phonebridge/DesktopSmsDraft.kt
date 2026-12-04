package dev.localworkbench.phonebridge

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.app.*
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.serialization.json.JsonObject
import java.util.UUID

internal class DesktopSmsDraft(private val app: Bridge) {
    private val channel = "desktop-sms-drafts"
    private val composer = ComponentName("dev.localworkbench.phone","dev.localworkbench.phone.CompanionSmsDraft")
    private val notifications get() = app.getSystemService(NotificationManager::class.java)
    fun available(): Boolean = app.prefs.value.desktopMode && app.prefs.value.desktopSmsDrafts &&
        app.permissions.has(POST_NOTIFICATIONS) && notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE &&
        runCatching { app.packageManager.checkSignatures(app.packageName,composer.packageName) == PackageManager.SIGNATURE_MATCH &&
            app.packageManager.getActivityInfo(composer,0).enabled }.getOrDefault(false)

    internal fun intent(id: String, p: JsonObject): Intent {
        require(UUID.fromString(id).toString() == id)
        val addresses = p.s("recipients")
        val body = p.s("body")
        require(addresses.length in 1..1000 && body.isNotBlank() && body.length <= 8000)
        val numbers = addresses.split(',', ';','\n').map(String::trim).filter(String::isNotEmpty)
        require(numbers.size in 1..20 && numbers.all { raw ->
            raw.filterNot { it.isWhitespace() || it in "()-." }.matches(Regex("""\+?[0-9]{1,20}"""))
        })
        return Intent().setComponent(composer).setData(Uri.parse("phonebridge-draft://message/$id"))
            .putExtra("draftId",id).putExtra("recipients",addresses).putExtra("body",body)
    }
    @SuppressLint("MissingPermission") // available() checks the runtime grant and notification channel.
    fun offer(id: String, p: JsonObject): Boolean {
        if (!available()) return false
        val draft = intent(id,p)
        notifications.createNotificationChannel(NotificationChannel(channel,"Desktop SMS drafts",NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(app,0,draft,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(id,1,Notification.Builder(app,channel).setSmallIcon(R.drawable.ic_device)
            .setContentTitle("SMS draft from your desktop").setContentText("Tap to review the message on this phone.")
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build())
        return true
    }
}
