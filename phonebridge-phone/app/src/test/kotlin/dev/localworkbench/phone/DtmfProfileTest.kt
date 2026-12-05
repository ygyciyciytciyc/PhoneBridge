package dev.localworkbench.phone

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DtmfProfileTest {
    @Test fun menuUsesTheSelectedGapAndDelayInOrder() = runBlocking {
        val events = mutableListOf<String>()
        val profile = DtmfTemplate.MENU.draft().copy(gapMs = 350)
        val done = playDtmfProfile(profile, { true }, { events.add(it.toString()) }, {},
            { events.add(it.action.name); "" }, { events.add("${it}ms") })
        assertTrue(done)
        assertEquals(listOf("PAUSE", "1", "500ms", "2000ms", "2", "500ms"), events)
    }

    @Test fun voicemailWaitsAfterTheConfirmedPinBeforeChoosingTheMailboxOption() = runBlocking {
        val profile = DtmfTemplate.VOICEMAIL.draft()
        val sent = StringBuilder()
        val waits = mutableListOf<Long>()
        val done = playDtmfProfile(profile, { true }, { sent.append(it); true }, {}, { prompt ->
            assertEquals(DtmfStep(DtmfAction.PRIVATE, "Voicemail PIN"), prompt)
            assertEquals("", sent.toString())
            "42"
        }, { millis ->
            if (millis == 2000L) assertEquals("42#", sent.toString())
            waits.add(millis)
        })
        assertTrue(done)
        assertEquals("42#1", sent.toString())
        assertEquals(listOf(240L, 240L, 240L, 2000L, 240L), waits)
    }

    @Test fun anUnansweredGateCannotSendOrBeReusedByTheNextRun() = runBlocking {
        val profile = DtmfTemplate.CONFERENCE.draft()
        val sent = StringBuilder()
        suspend fun run(gate: CompletableDeferred<String>) = playDtmfProfile(profile, { true },
            { sent.append(it); true }, {}, { if (it.action == DtmfAction.PRIVATE) gate.await() else "" }, {})
        val first = CompletableDeferred<String>()
        val interrupted = async(start = CoroutineStart.UNDISPATCHED) { run(first) }
        assertEquals("", sent.toString())
        interrupted.cancelAndJoin()
        first.complete("111")
        val second = CompletableDeferred<String>()
        val finished = async(start = CoroutineStart.UNDISPATCHED) { run(second) }
        assertEquals("", sent.toString())
        second.complete("42")
        assertTrue(finished.await())
        assertEquals("42#", sent.toString())
    }

    @Test fun losingTheCallDuringAGapOrAPromptStopsAllRemainingDigits() = runBlocking {
        var active = true
        val sent = mutableListOf<Char>()
        val digits = DtmfProfile(name = "Digits", steps = listOf(DtmfStep(DtmfAction.TONES, "*09#")))
        assertFalse(playDtmfProfile(digits, { active }, sent::add, {}, { error("Unexpected prompt") }, { active = false }))
        assertEquals(listOf('*'), sent)
        active = true
        assertFalse(playDtmfProfile(DtmfTemplate.VOICEMAIL.draft(), { active }, sent::add, {},
            { active = false; "456" }, {}))
        assertEquals(listOf('*'), sent)
    }

    @Test fun rejectsInvalidSequencesAndNeverSendsPartOfAnInvalidPrivateValue() = runBlocking {
        val profile = DtmfTemplate.VOICEMAIL.draft()
        fun checkInvalid(step: DtmfStep) = assertFalse(profile.copy(steps = profile.steps + step).valid)
        checkInvalid(DtmfStep(DtmfAction.TONES, "1A"))
        checkInvalid(DtmfStep(DtmfAction.DELAY, "-1"))
        checkInvalid(DtmfStep(DtmfAction.DELAY, "120001"))
        checkInvalid(DtmfStep(DtmfAction.PRIVATE, " "))
        assertFalse(profile.copy(gapMs = 0).valid)
        assertFalse(profile.copy(steps = emptyList()).valid)
        assertFalse(playDtmfProfile(profile, { true }, { error("Unexpected tone") }, {}, { "45X" }, {}))
        assertFalse(playDtmfProfile(profile.copy(gapMs = -1), { true }, { error("Unexpected tone") },
            { error("Unexpected step") }, { error("Unexpected prompt") }, {}))
    }
}
