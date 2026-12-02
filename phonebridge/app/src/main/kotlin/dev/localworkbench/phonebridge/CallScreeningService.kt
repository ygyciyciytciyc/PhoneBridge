package dev.localworkbench.phonebridge

import android.Manifest.permission.READ_CONTACTS
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import android.telecom.Call
import android.telecom.TelecomManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CallScreeningService : android.telecom.CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        val incoming = details.callDirection == Call.Details.DIRECTION_INCOMING
        // Wi-Fi carries events and control. Samsung Phone always alerts on its normal schedule.
        if (incoming) respondToCall(details, CallResponse.Builder().build())
        val app = application as Bridge
        if (app.localDialer.selected || !app.prefs.value.calls || !app.prefs.value.enabled || !app.permissions.screening) return
        val number = details.handle?.takeIf {
            it.scheme == "tel" && details.handlePresentation == TelecomManager.PRESENTATION_ALLOWED
        }?.schemeSpecificPart
        val emergency = details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) ||
            details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) ||
            app.controller.emergencyOrUnknown(number)
        app.scope.launch {
            val caller = if (number != null && app.permissions.has(READ_CONTACTS)) withContext(Dispatchers.IO) {
                val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                runCatching {
                    contentResolver.query(uri, arrayOf(PhoneLookup._ID, PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) to it.getString(1) else null
                    }
                }.getOrNull()
            } else null
            val session = CallSession(number = number, contactId = caller?.first,
                contactName = caller?.second ?: details.contactDisplayName,
                direction = if (incoming) "incoming" else "outgoing",
                state = if (incoming) Phase.INCOMING else Phase.DIALING,
                simId = app.status.simId(details.accountHandle),
                capabilities = if (incoming && app.controller.basicTelecom && !emergency) listOf("answer", "reject") else emptyList())
            app.calls.observe("screen:${details.creationTimeMillis}:${details.accountHandle?.id.orEmpty()}",
                app.calls.supplementScreen(session), emergency)
        }
    }
}
