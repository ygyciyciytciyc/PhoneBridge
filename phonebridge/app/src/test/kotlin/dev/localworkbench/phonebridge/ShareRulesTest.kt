package dev.localworkbench.phonebridge

import org.junit.Assert.*
import org.junit.Test

class ShareRulesTest {
    @Test fun onlySavedPeersBecomeDiscoverable() {
        val peer = ShareContact("new-key", "Galaxy")
        val existing = ShareContact("saved-key", "Desktop")
        val initial = Prefs(shareContacts = listOf(existing))
        assertSame(initial, initial.withShareChoice(ContactSaveChoice.ONCE, peer))

        val never = initial.withShareChoice(ContactSaveChoice.NEVER, peer)
        assertEquals(listOf(existing), never.shareContacts)
        assertEquals(setOf(digest(peer.key.toByteArray())), never.neverSave)
        assertFalse(never.hideSavePrompt)

        val hidden = initial.withShareChoice(ContactSaveChoice.HIDE, peer)
        assertEquals(listOf(existing), hidden.shareContacts)
        assertTrue(hidden.hideSavePrompt)

        val saved = initial.withShareChoice(ContactSaveChoice.ALWAYS, peer)
        val renamed = peer.copy(name = "Galaxy renamed")
        assertEquals(listOf(existing, renamed), saved.withShareChoice(ContactSaveChoice.ALWAYS, renamed).shareContacts)
    }

    @Test fun receivedNamesStayInsideDownloads() {
        assertEquals("a.bin",cleanShareName("../../a.bin"))
        assertEquals("a.bin",cleanShareName("..\\a.bin"))
        assertEquals("Shared file",cleanShareName(".."))
        assertEquals("ab_cd",cleanShareName("ab\u0000cd"))
    }
    @Test fun manifestsBoundCountSizeAndPermitEmptyFiles() {
        val zero=FileMeta("test.bin",0,"application/octet-stream")
        val tib=1_099_511_627_776L
        assertEquals(tib, SHARE_MAX_BYTES)
        checkManifest(listOf(zero.copy(size=tib)))
        checkManifest(listOf(zero.copy(size=tib-1),zero.copy(size=1)))
        assertThrows(IllegalArgumentException::class.java){checkManifest(listOf(zero.copy(size=tib+1)))}
        checkManifest(listOf(zero))
        checkManifest(List(100){zero},Prefs().fileLimit)
        checkManifest(List(1001){zero},1001)
        assertThrows(FileCountExceeded::class.java){checkManifest(List(101){zero},100)}
        for(bad in listOf(emptyList(),List(SHARE_MAX_FILES+1){zero},listOf(zero.copy(size=-1)),listOf(zero.copy(size=SHARE_MAX_BYTES),zero.copy(size=1))))
            assertTrue(runCatching { checkManifest(bad) }.isFailure)
    }
}
