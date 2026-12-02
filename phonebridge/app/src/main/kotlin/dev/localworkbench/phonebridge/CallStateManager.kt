package dev.localworkbench.phonebridge

import android.telecom.*
import android.telephony.TelephonyManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal fun CallSession.afterOffhook(uninterruptedRing: String?): CallSession = when {
    state == Phase.DIALING -> copy(state = Phase.CONNECTING)
    state == Phase.INCOMING || state == Phase.RINGING -> copy(
        state = if (direction == "incoming" && id == uninterruptedRing) Phase.ACTIVE else Phase.CONNECTING,
        capabilities = capabilities - listOf("answer", "answer.video", "reject")
    )
    else -> this
}

internal fun CallSession.withObservedTimes(previous: CallSession?, observedAt: Long) = copy(
    connectedAt = connectedAt ?: previous?.connectedAt ?: observedAt.takeIf { state == Phase.ACTIVE },
    endedAt = observedAt.takeIf { state == Phase.DISCONNECTED }
)

class CallStateManager(private val app:Bridge) {
    val live=MutableStateFlow<Map<String,CallSession>>(emptyMap())
    private val sources=mutableMapOf<String,String>()
    private val protected=mutableSetOf<String>()
    private var lastNetworkState: Int? = null
    private var uninterruptedRing: String? = null
    private val eventByPhase=mapOf(Phase.INCOMING to "call.incoming",Phase.DIALING to "call.outgoing",
        Phase.ACTIVE to "call.connected",Phase.HOLDING to "call.holding",Phase.DISCONNECTED to "call.ended")
    /** Losing the data link is not a hang-up. Remove stale UI without inventing a history entry. */
    fun forgetCellular(): Boolean {
        val ids=live.value.values.filter { it.provider=="cellular" }.map { it.id }.toSet()
        if(ids.isEmpty())return false
        sources.entries.removeAll { it.value in ids }
        protected.removeAll(ids)
        live.update { it-ids }
        resetNetworkObservation()
        return true
    }
    fun fromDialer(rows: List<Pair<CallSession,Boolean>>) {
        val ids=rows.map { it.first.id }.toSet()
        live.value.values.filter { it.provider=="cellular" && it.id !in ids }.forEach { publish(it.copy(state=Phase.DISCONNECTED,capabilities=emptyList())) }
        rows.forEach { (call,restricted) ->
            if(restricted) protected.add(call.id) else protected.remove(call.id)
            publish(call)
        }
    }
    fun get(id:String)=live.value[id]
    fun protected(id:String)=id in protected
    fun fromSource(key:String)=sources[key]?.let(::get)
    fun wasScreened(id:String)=sources.any { it.value==id && it.key.startsWith("screen:") }
    fun removeObservation(key:String) {
        val id=sources.remove(key)?:return
        if(!sources.containsValue(id))get(id)?.let { publish(it.copy(state=Phase.DISCONNECTED)) }
    }
    fun observe(key:String, candidate:CallSession, emergency:Boolean=false, merge:Boolean=true):CallSession {
        if(candidate.provider=="cellular" && app.localDialer.selected)return candidate
        val known=fromSource(key)
        val match=known ?: if (!merge || candidate.number.isNullOrBlank()) null else live.value.values.filter {
            it.provider==candidate.provider && it.number!=null && android.telephony.PhoneNumberUtils.compare(it.number,candidate.number) &&
                (it.direction==candidate.direction || it.direction=="unknown" || candidate.direction=="unknown") &&
                sources.none { pair->pair.key.substringBefore(':')==key.substringBefore(':') && pair.value==it.id }
        }.singleOrNull()
        val out=if(match==null) candidate else match.copy(number=candidate.number?:match.number,
            contactName=candidate.contactName?:match.contactName, contactId=candidate.contactId?:match.contactId,
            simId=candidate.simId?:match.simId, state=candidate.state,
            direction=if(candidate.direction=="unknown")match.direction else candidate.direction,
            videoState=candidate.videoState.takeUnless { it=="unknown" }?:match.videoState,
            audioRoute=candidate.audioRoute.takeUnless { it=="unknown" }?:match.audioRoute,
            automaticVoicemailEligible=match.automaticVoicemailEligible || candidate.automaticVoicemailEligible,
            capabilities=(match.capabilities+candidate.capabilities).distinct())
        sources[key]=out.id
        if(emergency) protected+=out.id
        return publish(out)
    }
    fun publish(s:CallSession):CallSession {
        val old=get(s.id)
        val now=System.currentTimeMillis()
        val next = s.withObservedTimes(old, now)
        if(next==old) return next
        live.update { if(next.state==Phase.DISCONNECTED) it-next.id else it+(next.id to next) }
        val payload=wire.encodeToJsonElement(next).jsonObject
        if(next.provider=="cellular" && app.prefs.value.calls || next.provider!="cellular" && app.prefs.value.voip) {
            app.link.send(Frame(if(old?.state==next.state) "call.updated" else eventByPhase[next.state]?:"call.updated",
                JsonObject(payload+("protected" to JsonPrimitive(protected(next.id))))))
            if(app.prefs.value.history) app.scope.launch { app.db.journal().record(Observation(next.id,next.createdAt,wire.encodeToString(next)));app.sync.request("history") }
        }
        if(next.state==Phase.DISCONNECTED) { sources.entries.removeAll { it.value==next.id }; protected-=next.id }
        return next
    }
    fun endSource(key:String) { fromSource(key)?.let { publish(it.copy(state=Phase.DISCONNECTED)) } }
    fun resetNetworkObservation() {
        lastNetworkState = null
        uninterruptedRing = null
    }
    fun telephony(state:Int) {
        if(!app.prefs.value.calls || app.localDialer.selected) return
        val cellular=live.value.values.filter { it.provider=="cellular" }
        val previous = lastNetworkState
        lastNetworkState = state
        when(state) {
            TelephonyManager.CALL_STATE_IDLE -> {
                uninterruptedRing = null
                cellular.filter { it.id !in app.telecom }.forEach { publish(it.copy(state=Phase.DISCONNECTED, capabilities=emptyList())) }
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                if(cellular.none { it.state in setOf(Phase.INCOMING,Phase.RINGING) })
                    observe("network:ring",CallSession(direction="incoming",state=Phase.RINGING))
                if (previous != TelephonyManager.CALL_STATE_RINGING) {
                    val sole = live.value.values.filter { it.provider == "cellular" }.singleOrNull()
                    uninterruptedRing = sole?.takeIf { previous != TelephonyManager.CALL_STATE_OFFHOOK && it.direction == "incoming" }?.id
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if(cellular.isEmpty()) observe("network:offhook",CallSession(state=Phase.CONNECTING))
                else cellular.singleOrNull()?.takeIf { it.id !in app.telecom }?.let { publish(it.afterOffhook(uninterruptedRing)) }
                uninterruptedRing = null
            }
        }
    }
    fun supplementScreen(session:CallSession):CallSession {
        val placeholder=live.value.values.singleOrNull { it.provider=="cellular" && it.number==null &&
            it.state in setOf(Phase.RINGING,Phase.INCOMING) && sources["network:ring"]==it.id }
        return if(placeholder==null) session else session.copy(id=placeholder.id,createdAt=placeholder.createdAt)
    }
}
