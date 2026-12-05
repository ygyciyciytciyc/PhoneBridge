package dev.localworkbench.phone

import kotlinx.coroutines.delay
import java.util.UUID

internal const val DTMF_KEYS = "0123456789*#"
internal const val DTMF_TONE_MS = 150L
internal const val DEFAULT_TONE_GAP_MS = 90
internal val toneGapRange = 50..5000
internal val menuDelayRange = 1..120000

internal fun validTones(value: String) = value.length in 1..128 && value.all { it in DTMF_KEYS }

internal enum class DtmfAction(val title: String) {
    TONES("Send digits"), DELAY("Timed delay"), PAUSE("Interactive pause"), PRIVATE("Private input")
}

internal data class DtmfStep(val action: DtmfAction, val value: String) {
    val valid: Boolean get() = when (action) {
        DtmfAction.TONES -> validTones(value)
        DtmfAction.DELAY -> value.toIntOrNull() in menuDelayRange
        DtmfAction.PAUSE, DtmfAction.PRIVATE -> value.isNotBlank() && value.length <= 100
    }

    val detail: String get() = if (action == DtmfAction.DELAY) "$value ms" else value
}

internal data class DtmfProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val gapMs: Int = DEFAULT_TONE_GAP_MS,
    val steps: List<DtmfStep> = emptyList(),
) {
    val valid: Boolean get() = id.isNotBlank() && name.isNotBlank() && name.length <= 64 &&
        gapMs in toneGapRange && steps.size in 1..64 && steps.all { it.valid } &&
        steps.any { it.action == DtmfAction.TONES || it.action == DtmfAction.PRIVATE }
}

internal enum class DtmfTemplate(val title: String, private val steps: List<DtmfStep>) {
    MENU("Phone menu", listOf(
        DtmfStep(DtmfAction.PAUSE, "Wait for the main menu"),
        DtmfStep(DtmfAction.TONES, "1"), DtmfStep(DtmfAction.DELAY, "2000"), DtmfStep(DtmfAction.TONES, "2"),
    )),
    VOICEMAIL("Voicemail", listOf(
        DtmfStep(DtmfAction.PRIVATE, "Voicemail PIN"), DtmfStep(DtmfAction.TONES, "#"),
        DtmfStep(DtmfAction.DELAY, "2000"), DtmfStep(DtmfAction.TONES, "1"),
    )),
    CONFERENCE("Conference code", listOf(
        DtmfStep(DtmfAction.PAUSE, "Wait for the meeting code prompt"),
        DtmfStep(DtmfAction.PRIVATE, "Meeting code"), DtmfStep(DtmfAction.TONES, "#"),
    ));

    fun draft() = DtmfProfile(name = title, steps = steps)
}

/** Runs in the keypad's coroutine. A gate is requested anew each time its step is reached. */
internal suspend fun playDtmfProfile(
    profile: DtmfProfile,
    canSend: () -> Boolean,
    tone: (Char) -> Boolean,
    onStep: (Int) -> Unit,
    awaitUser: suspend (DtmfStep) -> String,
    wait: suspend (Long) -> Unit = { delay(it) },
): Boolean {
    if (!profile.valid) return false
    for ((index, step) in profile.steps.withIndex()) {
        if (!canSend()) return false
        onStep(index)
        val digits = when (step.action) {
            DtmfAction.DELAY -> { wait(step.value.toLong()); continue }
            DtmfAction.PAUSE -> { awaitUser(step); continue }
            DtmfAction.PRIVATE -> awaitUser(step).takeIf(::validTones) ?: return false
            DtmfAction.TONES -> step.value
        }
        for (digit in digits) {
            if (!canSend() || !tone(digit)) return false
            wait(DTMF_TONE_MS + profile.gapMs)
        }
    }
    return canSend()
}
