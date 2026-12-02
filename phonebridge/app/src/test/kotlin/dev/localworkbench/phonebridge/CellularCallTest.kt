package dev.localworkbench.phonebridge

import android.telephony.TelephonyManager.CALL_STATE_IDLE
import android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
import android.telephony.TelephonyManager.CALL_STATE_RINGING
import org.junit.Assert.*
import org.junit.Test

class CellularCallTest {
    @Test fun screenedCallCanOmitItsSimWhenExactlyOneLineIsRinging() {
        val ringing = mapOf(1 to CALL_STATE_IDLE, 2 to CALL_STATE_RINGING)
        assertTrue(matchesRingingSim(null, ringing))
        assertTrue(matchesRingingSim(2, ringing))
        assertFalse(matchesRingingSim(1, ringing))
        assertFalse(matchesRingingSim(null, emptyMap()))
        assertFalse(matchesRingingSim(null, mapOf(2 to CALL_STATE_IDLE)))
        assertFalse(matchesRingingSim(2, ringing + (1 to CALL_STATE_OFFHOOK)))
        assertFalse(matchesRingingSim(null, ringing + (1 to CALL_STATE_RINGING)))
    }

    @Test fun answeringTheOneObservedIncomingCallEndsRingingAndStartsTheCall() {
        val ring = CallSession(direction = "incoming", state = Phase.INCOMING,
            capabilities = listOf("answer", "reject", "open"))
        val answered = ring.afterOffhook(ring.id)
        assertEquals(Phase.ACTIVE, answered.state)
        assertEquals(listOf("open"), answered.capabilities)
        assertSame(answered, answered.afterOffhook(null))
    }

    @Test fun offhookAloneCannotConfirmRemoteAnswerOrCallWaiting() {
        val call = CallSession(direction = "outgoing", state = Phase.DIALING)
        assertEquals(Phase.CONNECTING, call.afterOffhook(call.id).state)
        val waiting = call.copy(direction = "incoming", state = Phase.RINGING)
        assertEquals(Phase.CONNECTING, waiting.afterOffhook(null).state)
        assertEquals(Phase.CONNECTING, waiting.afterOffhook("other").state)
        val held = call.copy(state = Phase.HOLDING)
        assertSame(held, held.afterOffhook(null))
    }

    @Test fun nativeCallTimerSurvivesRepeatedSnapshotsHoldAndHangup() {
        val dial = CallSession(direction = "outgoing", createdAt = 1000, state = Phase.DIALING)
        assertNull(dial.withObservedTimes(null, 1100).connectedAt)
        val active = dial.copy(state = Phase.ACTIVE)
        val initial = active.withObservedTimes(dial, 2000)
        assertEquals(2000L, initial.connectedAt)
        assertEquals(initial, active.withObservedTimes(initial, 2500))
        val carrierTimed = active.copy(connectedAt = 1900).withObservedTimes(initial, 2600)
        val held = dial.copy(state = Phase.HOLDING).withObservedTimes(carrierTimed, 3000)
        val ended = dial.copy(state = Phase.DISCONNECTED).withObservedTimes(held, 4500)
        assertEquals(1900L, ended.connectedAt)
        assertEquals(4500L, ended.endedAt)
    }

    @Test fun samsungElapsedClockMustAdvanceOnTheSameCall() {
        assertEquals(12L, callTimerSeconds("00:12"))
        assertEquals(3661L, callTimerSeconds("1:01:01"))
        assertNull(callTimerSeconds("Calling…"))
        assertNull(callTimerSeconds("02:60"))
        val call = CallSession(createdAt=100_000, direction="outgoing", state=Phase.CONNECTING)
        val timer = AdvancingCallTimer()
        assertNull(timer.confirmed(call, 1020, 110_000, 8500))
        assertNull(timer.confirmed(call, 3, 110_000, 8500))
        assertNull(timer.confirmed(call, 3, 110_500, 9000))
        assertEquals(107_000L, timer.confirmed(call, 4, 111_000, 9500))
        assertNull(timer.confirmed(call.copy(id="other"), 5, 112_000, 10_500))
        timer.reset()
        assertNull(timer.confirmed(call, 6, 113_000, 11_500))
    }
}
