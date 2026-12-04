package dev.localworkbench.phone

import org.junit.Assert.*
import org.junit.Test

class SpamPolicyTest {
    private val n = setOf("+12025550183", "2025550183")
    private fun decision(options: SpamOptions = SpamOptions(), rules: List<SpamRule> = emptyList(),
                         contact: Boolean? = false, local: Reputation? = null, feed: Reputation? = null,
                         sources: Int = 1, failed: Boolean = false, calls: Int = 1) =
        decideSpam(options, n, rules, contact, local, feed, sources, failed, calls)

    @Test fun patternsAreAnchoredAndAllowFormatting() {
        assertEquals("+1202", cleanPattern("00 1 (202)", "prefix"))
        assertEquals("+1202", cleanPattern("+١\u00a0٢٠٢", "prefix"))
        assertTrue(wildcardMatches("+1202???01*", n.first()))
        assertFalse(wildcardMatches("+1202??01*", n.first()))
        assertTrue(wildcardMatches("1*83*", "183"))
        assertFalse(wildcardMatches("202*", n.first()))
        listOf("*", "??", "[0-9]", "+123*#").forEach { assertThrows(IllegalArgumentException::class.java) { cleanPattern(it,"wildcard") } }
        assertTrue(decision(rules = listOf(SpamRule("wildcard", "*0183"))).reject)
        assertFalse(decision(rules = listOf(SpamRule("block", "0183"))).reject)
        assertTrue(decision(rules = listOf(SpamRule("prefix", "1202"))).reject)
    }
    @Test fun allowlistAndExplicitBlockPrecedeRiskAndRepeatException() {
        val block = SpamRule("prefix", "+1")
        val opts = SpamOptions(BLOCK_SPAM, blockUnknown = true, trustContacts = true, allowRepeat = true)
        val feed = Reputation("Scam", 2)
        assertFalse(decision(opts, listOf(block, SpamRule("allow", n.first())), feed = feed).reject)
        assertFalse(decision(opts, listOf(block), true, feed = feed).reject)
        assertTrue(decision(opts, listOf(block), calls = 2).reject)
        assertTrue(decision(opts, feed = feed, calls = 2).reject)
    }
    @Test fun unknownAndRepeatRequirePositiveEvidence() {
        val opts = SpamOptions(blockUnknown = true, allowRepeat = true)
        assertTrue(decision(opts).reject)
        assertFalse(decision(opts, contact = null).reject)
        assertFalse(decision(opts, calls = 2).reject)
        assertTrue(decision(opts.copy(allowRepeat = false), calls = 3).reject)
        assertFalse(decision(SpamOptions(BLOCK_SPAM), failed = true, calls = 10).reject)
    }
    @Test fun localReportsOverrideFeedsAndScoresRespectChosenMode() {
        val spam = Reputation("Report", 1)
        assertEquals(65, decision(feed = spam).score)
        assertEquals(75, decision(feed = spam, sources = 2).score)
        assertFalse(decision(feed = Reputation("Scam", 2)).reject)
        assertTrue(decision(SpamOptions(BLOCK_SPAM), feed = spam).reject)
        assertFalse(decision(SpamOptions(BLOCK_HIGH), feed = spam).reject)
        assertEquals(100, decision(SpamOptions(BLOCK_HIGH), feed = spam, failed = true).score)
        assertFalse(decision(SpamOptions(BLOCK_SPAM), local = Reputation("My business", 0), feed = spam).reject)
    }
}
