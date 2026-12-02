package dev.localworkbench.phonebridge

import android.Manifest.permission.CALL_PHONE
import android.content.*
import android.net.Uri
import android.os.Bundle
import android.telecom.*
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal fun matchesRingingSim(screenedSim: Int?, states: Map<Int, Int>): Boolean {
    val busy = states.filterValues { it != TelephonyManager.CALL_STATE_IDLE }.entries.singleOrNull() ?: return false
    return busy.value == TelephonyManager.CALL_STATE_RINGING && (screenedSim == null || busy.key == screenedSim)
}

class CallController(private val app:Bridge) {
    val basicTelecom get()=app.prefs.value.telecomFallback && app.permissions.has(android.Manifest.permission.ANSWER_PHONE_CALLS) &&
        app.permissions.has(android.Manifest.permission.READ_PHONE_STATE)
    @Suppress("DEPRECATION")
    private fun basicControlFailure(type: String, s: CallSession): String? {
        if(app.checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS)!=android.content.pm.PackageManager.PERMISSION_GRANTED ||
            app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)!=android.content.pm.PackageManager.PERMISSION_GRANTED ||
            !app.prefs.value.telecomFallback) return "Enable phone answering access in PhoneBridge."
        if (app.calls.live.value.size != 1 || !app.calls.wasScreened(s.id) || s.number.isNullOrBlank())
            return "Samsung could not identify a single incoming call."
        val tm = app.getSystemService(TelephonyManager::class.java)
        val subscriptions = app.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty()
        val states = subscriptions.associate { it.subscriptionId to tm.createForSubscriptionId(it.subscriptionId).callStateForSubscription }
        if (!matchesRingingSim(s.simId?.toIntOrNull(), states)) return "Samsung did not report a single matching ringing SIM."
        val telecom=app.getSystemService(TelecomManager::class.java)
        if (type == "call.answer") telecom.acceptRingingCall(VideoProfile.STATE_AUDIO_ONLY)
        else if (!telecom.endCall()) return "Samsung did not accept the decline request."
        return null
    }

    suspend fun incomingControlFailure(type: String, payload: JsonObject): String? {
        val id = payload.s("callId")
        val call = app.calls.get(id) ?: return "This call has already ended."
        if (call.provider != "cellular" || id in app.telecom)
            return if (execute(type, payload)) null else "This call control is unavailable."
        if (app.calls.protected(id) || !app.prefs.value.desktopMode || !app.prefs.value.calls)
            return "Desktop control is unavailable for this call."
        if (call.direction != "incoming" || call.state !in setOf(Phase.INCOMING, Phase.RINGING))
            return "This call is no longer ringing."
        if (payload.b("receiveVideo")) return "Samsung Phone must answer this video call."
        val failure = try { basicControlFailure(type, call) }
            catch (_: SecurityException) { "Android denied phone answering access." }
            catch (_: UnsupportedOperationException) { "This device does not expose cellular call control." }
        if (failure != null && !(app.prefs.value.accessibility && app.access?.act(type, call) == true)) return failure

        val observed = withTimeoutOrNull(3500) {
            app.calls.live.first { sessions ->
                val current = sessions[id]
                current == null || (type == "call.answer" && current.state in setOf(Phase.ACTIVE, Phase.HOLDING))
            }
        } ?: return "Samsung has not confirmed the call changed state."
        return if (type == "call.answer" && id !in observed) "The call ended before Samsung confirmed the answer." else null
    }
    fun emergencyOrUnknown(number:String?):Boolean {
        if(number.isNullOrBlank()) return true
        return runCatching { app.getSystemService(TelephonyManager::class.java).isEmergencyNumber(number) }.getOrDefault(true)
    }
    private fun dialable(s:String)=s.matches(Regex("[+]?[0-9]{3,15}")) && !emergencyOrUnknown(s)
    fun execute(type:String,p:JsonObject):Boolean {
        return try { dispatch(type,p) } catch (_:SecurityException) { false }
    }
    private fun dispatch(type:String,p:JsonObject):Boolean {
        val prefs=app.prefs.value
        if(type=="call.validateDial" || type=="call.dial") {
            val number=p.s("number")
            if(!prefs.calls || !prefs.desktopMode || !dialable(number)) return false
            if(type=="call.validateDial") return false
            if(app.checkSelfPermission(CALL_PHONE)!=android.content.pm.PackageManager.PERMISSION_GRANTED) return false
            val tm=app.getSystemService(TelecomManager::class.java)
            val extras=Bundle()
            val sim=p.s("simId")
            if(sim.isNotEmpty()) {
                if(app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)!=android.content.pm.PackageManager.PERMISSION_GRANTED) return false
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, tm.callCapablePhoneAccounts.firstOrNull { app.status.simId(it)==sim }?:return false)
            }
            if(p.b("video")) {
                if(!prefs.carrierVideo || !app.permissions.inCall || !app.permissions.has(android.Manifest.permission.READ_PHONE_STATE)) return false
                val account=if(sim.isNotEmpty()) tm.callCapablePhoneAccounts.firstOrNull { app.status.simId(it)==sim }
                    else tm.getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL)
                if(account==null || tm.getPhoneAccount(account)?.hasCapabilities(PhoneAccount.CAPABILITY_VIDEO_CALLING)!=true) return false
                extras.putInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE,VideoProfile.STATE_RX_ENABLED)
            }
            tm.placeCall(Uri.fromParts("tel",number,null),extras); return true
        }
        val id=p.s("callId"); val s=app.calls.get(id)?:return false
        if(app.calls.protected(id) || !prefs.desktopMode || (s.provider=="cellular" && !prefs.calls)) return false
        if (type in setOf("call.voicemail.prepare","call.validateControl","call.validateTransfer","call.transfer.desktop")) return false
        if(s.provider!="cellular") return prefs.voip && (app.notifications?.voipAction(type,id)==true ||
            app.access?.act(type,s)==true)
        if(type=="call.open" && app.permissions.has(android.Manifest.permission.READ_PHONE_STATE)) {
            app.getSystemService(TelecomManager::class.java).showInCallScreen(false);return true
        }
        if(type.startsWith("call.video.")) return app.video.control(type,p,id)
        val call=app.telecom[id]?:return prefs.accessibility && app.access?.act(type,s)==true
        if(!app.permissions.inCall) return false
        when(type) {
            "call.answer" -> { if(s.state !in setOf(Phase.INCOMING,Phase.RINGING)) return false
                if(p.b("receiveVideo") && (!prefs.carrierVideo || call.videoCall==null)) return false
                call.answer(if(p.b("receiveVideo"))VideoProfile.STATE_RX_ENABLED else VideoProfile.STATE_AUDIO_ONLY) }
            "call.reject" -> { if(s.state !in setOf(Phase.INCOMING,Phase.RINGING)) return false; call.reject(false,null) }
            "call.hangup" -> call.disconnect()
            "call.hold" -> { if(!call.details.can(Call.Details.CAPABILITY_HOLD) || s.state!=Phase.ACTIVE) return false; call.hold() }
            "call.resume" -> { if(!call.details.can(Call.Details.CAPABILITY_HOLD) || s.state!=Phase.HOLDING) return false; call.unhold() }
            "call.conference" -> { val other=app.telecom[p.s("otherId")]?:return false; if(other !in call.conferenceableCalls || app.calls.protected(p.s("otherId"))) return false; call.conference(other) }
            "call.dtmf" -> { val tone=p.s("tone").singleOrNull()?.takeIf { it in "0123456789*#" }?:return false
                if(s.state!=Phase.ACTIVE) return false; call.playDtmfTone(tone); android.os.Handler(app.mainLooper).postDelayed({call.stopDtmfTone()},140) }
            "call.mute" -> (app.inCall?:return false).setMuted(p.b("muted"))
            "call.transfer.phone" -> return app.inCall?.routeToPhone()==true
            else -> return false
        }
        return true
    }
}

class VideoCallManager(private val app:Bridge) {
    private val requests=mutableMapOf<String,VideoProfile>()
    private val callbacks=mutableMapOf<String,Pair<InCallService.VideoCall,InCallService.VideoCall.Callback>>()
    fun watch(id:String,vc:InCallService.VideoCall?) {
        if(callbacks[id]?.first===vc) return
        clear(id); if(vc==null || !app.permissions.inCall) return
        val cb=object: InCallService.VideoCall.Callback() {
            override fun onSessionModifyRequestReceived(p:VideoProfile) { requests[id]=p; app.link.send(Frame("call.video.requested",obj("callId" to id,"state" to p.videoState))) }
            override fun onSessionModifyResponseReceived(r:Int,a:VideoProfile?,b:VideoProfile?) { requests.remove(id); app.link.send(Frame("call.video.changed",obj("callId" to id,"status" to r,"state" to b?.videoState))) }
            override fun onCallSessionEvent(event:Int) {}
            override fun onPeerDimensionsChanged(w:Int,h:Int) {}
            override fun onVideoQualityChanged(q:Int) {}
            override fun onCallDataUsageChanged(bytes:Long) {}
            override fun onCameraCapabilitiesChanged(c:android.telecom.VideoProfile.CameraCapabilities?) {}
        }
        vc.registerCallback(cb); callbacks[id]=vc to cb
    }
    fun clear(id:String) { callbacks.remove(id)?.let { it.first.unregisterCallback(it.second) }; requests.remove(id) }
    fun control(type:String,p:JsonObject,id:String):Boolean {
        val call=app.telecom[id]?:return false
        val vc=call.videoCall?:return false
        if(!app.permissions.inCall || !app.prefs.value.carrierVideo) return false
        // No remote action can turn on the handset camera. Receive-only and voice are explicit capabilities.
        when(type) {
            "call.video.request" -> { if(!call.details.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX)) return false; vc.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_RX_ENABLED)) }
            "call.video.accept" -> { if(requests.remove(id)==null) return false; vc.sendSessionModifyResponse(VideoProfile(if(p.b("voiceOnly")) VideoProfile.STATE_AUDIO_ONLY else VideoProfile.STATE_RX_ENABLED)) }
            "call.video.reject" -> { if(requests.remove(id)==null) return false; vc.sendSessionModifyResponse(VideoProfile(call.details.videoState)) }
            "call.video.disable" -> vc.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_AUDIO_ONLY))
            else -> return false
        }; return true
    }
}
