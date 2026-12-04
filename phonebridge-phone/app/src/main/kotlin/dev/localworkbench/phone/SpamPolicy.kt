package dev.localworkbench.phone

internal const val REPEAT_WINDOW = 15 * 60 * 1000L
internal const val WARN = "Warn"
internal const val BLOCK_SPAM = "Block known spam"
internal const val BLOCK_HIGH = "Block high risk"
internal val spamModes = listOf(WARN, BLOCK_SPAM, BLOCK_HIGH)
internal val ruleTitles = linkedMapOf("allow" to "Allow number", "block" to "Block exact number",
    "prefix" to "Block prefix", "wildcard" to "Block wildcard")

internal data class SpamRule(val kind: String, val value: String)
internal data class SpamOptions(
    val mode: String = WARN, val blockPrivate: Boolean = false, val blockUnknown: Boolean = false,
    val trustContacts: Boolean = false, val allowRepeat: Boolean = false
)
internal data class SpamDecision(val reject: Boolean = false, val score: Int = 0, val reason: String = "",
                                 val attempts: Int = 0) {
    fun description(): String = listOf(if (reject) "Reject" else "Allow", "Risk $score/100",
        reason.ifBlank { "No risk signals" }, if (attempts > 1) "$attempts calls in 15 min" else "")
        .filter(String::isNotEmpty).joinToString(" · ")
}

internal fun cleanPattern(input: String, kind: String): String {
    require(kind in ruleTitles && input.length <= 96) { "Invalid rule" }
    val raw = buildString {
        for (ch in input) {
            if (ch.isWhitespace() || ch in "().-") continue
            append(ch.digitToIntOrNull()?.digitToChar() ?: ch)
        }
    }
    val value = if (raw.startsWith("00")) "+" + raw.drop(2) else raw
    val syntax = if (kind == "wildcard") Regex("\\+?[0-9?*]{1,32}") else Regex("\\+?[0-9]{1,20}")
    require(syntax.matches(value) && value.any { it in '0'..'9' }) { "Enter digits and an optional leading +. Wildcards accept * and ?." }
    if (kind == "wildcard") require('*' in value || '?' in value) { "Include * or ? in a wildcard" }
    return value
}

// Full-number glob. '*' consumes digits only, '?' consumes exactly one digit.
internal fun wildcardMatches(pattern: String, number: String): Boolean {
    if (pattern.startsWith('+') != number.startsWith('+')) return false
    var p = 0
    var n = 0
    var star = -1
    var retry = 0
    while (n < number.length) {
        when {
            p < pattern.length && (pattern[p] == number[n] || pattern[p] == '?') -> { p++; n++ }
            p < pattern.length && pattern[p] == '*' -> { star = p++; retry = n }
            star >= 0 -> { p = star + 1; n = ++retry }
            else -> return false
        }
    }
    while (p < pattern.length && pattern[p] == '*') p++
    return p == pattern.length
}

internal fun decideSpam(options: SpamOptions, numbers: Set<String>, rules: List<SpamRule>,
                        contact: Boolean?, local: Reputation?, community: Reputation?, sources: Int,
                        failedVerification: Boolean, attempts: Int): SpamDecision {
    fun matches(rule: SpamRule) = numbers.any { n -> when (rule.kind) {
        "prefix" -> n.startsWith(rule.value) || n.removePrefix("+").startsWith(rule.value)
        "wildcard" -> wildcardMatches(rule.value, if (rule.value.startsWith('+')) n else n.removePrefix("+"))
        else -> n == rule.value
    } }
    if (rules.any { it.kind == "allow" && matches(it) } || options.trustContacts && contact == true)
        return SpamDecision(reason = "Allowlisted", attempts = attempts)
    val hit = rules.firstOrNull { it.kind != "allow" && matches(it) }
    if (hit != null) return SpamDecision(true, 100, "${ruleTitles.getValue(hit.kind)} · ${hit.value}", attempts)

    val evidence = local ?: community
    val base = when (evidence?.level) { 2 -> 90; 1 -> 65; else -> 0 }
    val reasons = mutableListOf<String>()
    evidence?.let { reasons += it.label; it.source?.let(reasons::add) }
    var score = base
    if (local == null && base > 0 && sources > 1) { score += 10; reasons += "$sources community lists" }
    if (failedVerification) { score += 35; reasons += "Carrier verification failed" }
    if (attempts > 1) { score += if (attempts >= 3) 15 else 5; reasons += "Repeated caller" }
    score = score.coerceAtMost(100)
    val limit = when (options.mode) { BLOCK_SPAM -> 65; BLOCK_HIGH -> 85; else -> 101 }
    if (score >= limit) return SpamDecision(true, score, reasons.joinToString(" · "), attempts)
    if (options.blockUnknown && contact == false) {
        if (options.allowRepeat && attempts > 1) reasons += "Repeat exception"
        else return SpamDecision(true, score, (reasons + "Outside contacts").joinToString(" · "), attempts)
    }
    return SpamDecision(false, score, reasons.joinToString(" · "), attempts)
}
