package dev.localworkbench.phonebridge

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable enum class Phase { IDLE, INCOMING, DIALING, CONNECTING, RINGING, ACTIVE, HOLDING, DISCONNECTING, DISCONNECTED }
@Serializable data class CallSession(val id: String = UUID.randomUUID().toString(), val number: String? = null,
    val contactId: String? = null, val contactName: String? = null, val provider: String = "cellular",
    val direction: String = "unknown", val state: Phase, val createdAt: Long = System.currentTimeMillis(),
    val connectedAt: Long? = null, val endedAt: Long? = null, val videoState: String = "unknown",
    val audioRoute: String = "unknown", val simId: String? = null, val capabilities: List<String> = emptyList(),
    val automaticVoicemailEligible:Boolean=false, val videoRequestedAt:Long? = null)
