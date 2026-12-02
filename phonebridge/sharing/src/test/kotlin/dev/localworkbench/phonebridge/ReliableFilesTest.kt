package dev.localworkbench.phonebridge
import org.junit.Assert.*
import org.junit.Test
class ReliableFilesTest {
    @Test fun sizesAndOffsetsAre64Bit(){
        val f=FileMeta("test.bin",10_000_000_000,"application/octet-stream");checkManifest(listOf(f))
        assertEquals(6_000_000_000L,validateCursors(listOf(f),listOf(FileCursor(6_000_000_000L))).single().offset)
        listOf(FileCursor(-1),FileCursor(f.size+1),FileCursor(f.size-1,true)).forEach{check(runCatching{validateCursors(listOf(f),listOf(it))}.isFailure)}
        check(runCatching{checkManifest(listOf(f.copy(size=SHARE_MAX_BYTES),f))}.isFailure)
    }
    @Test fun routesByExtensionAndUserRules(){
        "pdf txt csv pptx xlsx xslx odf odt ods odp".split(" ").forEach{assertEquals("Documents",ReceiveFolders.folder("X."+it.uppercase(),emptyMap()))}
        assertEquals("DCIM",ReceiveFolders.folder("mobile.JpG",emptyMap()));assertEquals("Download",ReceiveFolders.folder("no-extension",emptyMap()))
        assertEquals("Download",ReceiveFolders.folder("a.txt",mapOf("txt" to "Download")));assertFalse(ReceiveFolders.validExt("../txt"))
    }
}
