package dev.localworkbench.phonebridge

import android.Manifest.permission.*
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityManager

class PermissionManager(private val app: Bridge) {
    fun has(permission: String) = app.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED
    val network get() = Build.VERSION.SDK_INT < 37 || has("android.permission.ACCESS_LOCAL_NETWORK")
    val screening get() = app.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    val listener get() = app.getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(ComponentName(app,NotificationBridgeService::class.java))
    val policy get() = app.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
    val inCall get() = runCatching { app.getSystemService(TelecomManager::class.java).hasManageOngoingCallsPermission() }.getOrDefault(false)
    val accessibility get() = app.getSystemService(AccessibilityManager::class.java)
        .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { it.resolveInfo.serviceInfo.packageName==app.packageName && it.resolveInfo.serviceInfo.name==CompanionAccessibilityService::class.java.name }
    fun flags() = obj("localNetwork" to network,
        "contacts" to has(READ_CONTACTS),"phone" to has(READ_PHONE_STATE),"dial" to has(CALL_PHONE),
        "answer" to has(ANSWER_PHONE_CALLS),"callLog" to has(READ_CALL_LOG),"screening" to screening,"notificationListener" to listener,
        "visibleNotification" to has(POST_NOTIFICATIONS),"accessibility" to accessibility,"policy" to policy,"manageOngoingCalls" to inCall)
}
