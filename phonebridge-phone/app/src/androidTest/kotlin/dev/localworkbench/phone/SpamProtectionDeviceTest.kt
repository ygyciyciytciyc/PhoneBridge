package dev.localworkbench.phone

import android.content.Context
import android.content.ContextWrapper
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SpamProtectionDeviceTest {
    private val name = "spam-test-" + UUID.randomUUID()
    private val n = "+12025550183"
    private val other = "+12025550184"
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: SpamDirectory
    private lateinit var book: PhoneData
    private lateinit var spam: SpamProtection
    @Before fun setup() {
        val ctx = object : ContextWrapper(target) {
            override fun getSharedPreferences(key: String, mode: Int) = target.getSharedPreferences("$name-$key", mode)
        }
        directory = SpamDirectory(ctx, "$name.db")
        book = PhoneData(ctx)
        spam = SpamProtection(ctx, book, directory)
    }
    @After fun cleanup() {
        directory.close()
        target.deleteDatabase("$name.db")
        target.deleteSharedPreferences("$name-phone")
        target.deleteSharedPreferences("$name-recent_screened_callers")
    }
    private fun load(source: String, content: String) = content.byteInputStream().use { spam.import(source, it) }

    @Test fun listReplacementIsAtomicAndMultipleSourcesAndLegacyLabelsSurvive() {
        assertEquals(2, load("community.txt", "\uFEFF# numbers\r\n$n\r\n$n\r\n$other"))
        assertEquals(1, load("alerts.csv", "number,name,risk\n$n,\"Example, Inc.\",2"))
        assertEquals(100, spam.assess(n).score)
        assertThrows(Exception::class.java) { load("alerts.csv", "$other,Valid,1\nbroken,Invalid,1") }
        assertEquals(100, spam.assess(n).score)
        assertEquals(1, load("alerts.csv", """[{"number":"$other","name":"Fictional business","risk":0}]"""))
        assertEquals(65, spam.assess(n).score)
        assertEquals(65, spam.assess(other).score)
        book.report(n, "My local label", 0)
        assertEquals(0, spam.assess(n).score)
        spam.removeSource("community.txt")
        assertEquals("Fictional business · alerts.csv", spam.assess(other).reason)
        assertEquals(listOf(SpamSource("alerts.csv", 1)), directory.sources())
    }

    @Test fun bulkImportIndexesFiftyThousandNumbersAndExpiryRollsBack() {
        val content = buildString { for (i in 0 until 50_000) append("+1202555").append(i.toString().padStart(5, '0')).append('\n') }
        assertEquals(50_000, load("bulk.txt", content))
        assertEquals(1, directory.lookup("+120255549999").first?.level)
        assertThrows(IllegalStateException::class.java) {
            n.byteInputStream().use { spam.import("bulk.txt", it) { false } }
        }
        assertEquals(50_000, directory.sources().single().count)
        assertEquals(1, directory.lookup("+120255549999").first?.level)
    }

    @Test fun contactMembershipRepeatWindowAndPersonalRules() {
        book.prefs.edit().putBoolean("blockUnknown", true).putBoolean("allowRepeat", true).apply()
        val now = System.currentTimeMillis()
        assertTrue(spam.assess(n, now, now = now) { false }.reject)
        assertTrue(spam.assess(n, now, now = now) { false }.reject)
        assertEquals(1, spam.assess(n, now = now) { false }.attempts)
        assertFalse(spam.assess(n, now + 10, now = now + 10) { false }.reject)
        assertFalse(spam.assess(other, now = now) { null }.reject)
        assertTrue(spam.assess(n, now + REPEAT_WINDOW + 11, now = now + REPEAT_WINDOW + 11) { false }.reject)
        spam.changeRule("wildcard", "+1 (202) ???-01*", true)
        assertTrue(spam.assess(n) { true }.reject)
        book.prefs.edit().putBoolean("trustContacts", true).apply()
        assertFalse(spam.assess(n) { true }.reject)
        assertFalse(spam.assess(n) { null }.reject)
        spam.changeRule("allow", "001 (202) 555-0183", true)
        assertFalse(spam.assess(n) { false }.reject)
        spam.changeRule("allow", n, false)
        assertTrue(spam.assess(n) { false }.reject)
    }

    @Test fun telecomPathsProtectEmergencyAndPrivateCallsAndShareOneAttempt() = runBlocking {
        spam.setOption("blockPrivate", true)
        spam.changeRule("prefix", "+1", true)
        val now = System.currentTimeMillis()
        val caller = ScreeningCaller(n, now)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            assertTrue(spam.screen(scope, caller, false) { false }.reject)
            assertTrue(spam.screen(scope, caller, true) { true }.reject)
            assertEquals(1, spam.assess(n).attempts)
            assertFalse(spam.screen(scope, caller.copy(incoming = false), false) { true }.reject)
            assertFalse(spam.screen(scope, caller.copy(protected = true), false) { true }.reject)
            assertFalse(spam.screen(scope, caller.copy(number = "112"), false) { true }.reject)
            assertFalse(spam.screen(scope, caller, true) { false }.reject)
            val hidden = caller.copy(number = null, hidden = true)
            assertTrue(spam.screen(scope, hidden, true) { true }.reject)
            assertFalse(spam.screen(scope, hidden.copy(protected = true), true) { true }.reject)
            spam.setOption("blockPrivate", false)
            assertFalse(spam.screen(scope, hidden, true) { true }.reject)
            // Blocked or unavailable providers cannot run past the response deadline.
            val start = android.os.SystemClock.elapsedRealtime()
            assertFalse(spam.screen(scope, caller, true) { Thread.sleep(2500); true }.reject)
            assertTrue(android.os.SystemClock.elapsedRealtime() - start < 2000)
        } finally { scope.cancel() }
    }

    @Test fun desktopImportIsBoundToOneSessionAndCommitsOnlyCompleteFiles() {
        val d = SpamDesktopSession(spam)
        val id = UUID.randomUUID().toString()
        val fixture = "$n\n$other\n".toByteArray()
        fun part(op: String, fields: JSONObject = JSONObject()) =
            d.execute("spam.import.$op", fields.put("upload", id)) { true }
        fun begin() = part("begin", JSONObject().put("name","desktop.txt").put("size",fixture.size))
        begin()
        val chunk = JSONObject().put("offset",0).put("data", Base64.encodeToString(fixture, Base64.NO_WRAP))
        assertThrows(Exception::class.java) { part("commit") }
        assertTrue(directory.sources().isEmpty())
        part("chunk",chunk)
        assertThrows(Exception::class.java) { part("chunk",chunk) }
        part("commit")
        assertEquals(2, directory.sources().single().count)
        assertTrue(d.execute("spam.check", JSONObject().put("number",n)) { true }!!.contains("65/100"))
        begin()
        d.close()
        assertThrows(Exception::class.java) { part("chunk",chunk) }
        assertEquals(2, directory.sources().single().count)
    }
}
