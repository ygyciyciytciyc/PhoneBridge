package dev.localworkbench.phonebridge

import android.os.OutcomeReceiver
import android.telecom.*

class AuthorizedInCallService: InCallService() {
    private val app get()=application as Bridge
    private val bindings=mutableMapOf<Call,Pair<String,Call.Callback>>()
    private var endpoints=listOf<CallEndpoint>()
    override fun onCallAdded(call:Call) {
        if(app.localDialer.selected || !app.permissions.inCall || !app.prefs.value.calls) return
        app.inCall=this
        val key="telecom:"+java.util.UUID.randomUUID()
        fun update() {
            val d=call.details
            val state=when(d.state) {
                Call.STATE_DIALING->Phase.DIALING; Call.STATE_RINGING->Phase.INCOMING; Call.STATE_ACTIVE->Phase.ACTIVE
                Call.STATE_HOLDING->Phase.HOLDING; Call.STATE_DISCONNECTED->Phase.DISCONNECTED; Call.STATE_DISCONNECTING->Phase.DISCONNECTING
                else->Phase.CONNECTING
            }
            val number=d.handle?.takeIf { d.handlePresentation==TelecomManager.PRESENTATION_ALLOWED }?.schemeSpecificPart
            val s=app.calls.observe(key,CallSession(number=number,contactName=d.contactDisplayName,
                direction=if(d.callDirection==Call.Details.DIRECTION_INCOMING)"incoming" else "outgoing", state=state,
                videoState=if(VideoProfile.isVideo(d.videoState))"video" else "voice",simId=app.status.simId(d.accountHandle),
                capabilities=buildList {
                    add("hangup");add("open");add("mute")
                    if(state==Phase.INCOMING) {add("answer");add("reject");if(app.prefs.value.carrierVideo && call.videoCall!=null)add("answer.video")}
                    if(d.can(Call.Details.CAPABILITY_HOLD))add(if(state==Phase.HOLDING)"resume" else "hold")
                    if(state==Phase.ACTIVE)add("dtmf")
                    if(call.conferenceableCalls.isNotEmpty())add("conference")
                    if(app.prefs.value.carrierVideo && call.videoCall!=null && d.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX))add("video.request")
                }),
                d.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) || d.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) || app.controller.emergencyOrUnknown(number))
            if(state!=Phase.DISCONNECTED) { app.telecom[s.id]=call; app.video.watch(s.id,call.videoCall) }
        }
        val cb=object: Call.Callback() {
            override fun onDetailsChanged(c:Call,d:Call.Details) { update() }
            override fun onStateChanged(c:Call,state:Int) { update() }
            override fun onVideoCallChanged(c:Call,v:InCallService.VideoCall?) { update() }
        }
        bindings[call]=key to cb; call.registerCallback(cb); update()
    }
    override fun onCallRemoved(call:Call) {
        bindings.remove(call)?.let { (key,cb)->call.unregisterCallback(cb); app.calls.endSource(key) }
        val id=app.telecom.entries.firstOrNull { it.value===call }?.key?:return
        app.telecom.remove(id); app.video.clear(id)
    }
    override fun onAvailableCallEndpointsChanged(e:List<CallEndpoint>) { endpoints=e }
    override fun onCallEndpointChanged(e:CallEndpoint) {
        app.link.send(Frame("call.audio.changed",obj("endpoint" to e.endpointType)))
    }
    override fun onMuteStateChanged(isMuted:Boolean) {app.link.send(Frame("call.audio.changed",obj("muted" to isMuted)))}
    fun routeToPhone():Boolean {
        val kind=CallEndpoint.TYPE_EARPIECE
        val target=endpoints.filter { it.endpointType==kind }.singleOrNull()?:return false
        requestCallEndpointChange(target,mainExecutor,object:OutcomeReceiver<Void,CallEndpointException>{
            override fun onResult(v:Void?) {}
            override fun onError(e:CallEndpointException) { app.link.send(Frame("call.audio.changed",obj("error" to "route_unavailable"))) }
        }); return true
    }
    override fun onDestroy() { bindings.keys.toList().forEach(::onCallRemoved); app.inCall=null; super.onDestroy() }
}
