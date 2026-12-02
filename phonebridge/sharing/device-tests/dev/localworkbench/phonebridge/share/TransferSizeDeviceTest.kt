package dev.localworkbench.phonebridge.share

import dev.localworkbench.phonebridge.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

/** The actual content metadata and resume validators shared by direct Wi-Fi and saved Bluetooth peers. */
class TransferSizeDeviceTest {
    @Test fun oneTebibyteSingleAndCombinedOffersAndOffsets() {
        val limit=1_099_511_627_776L
        fun manifest(vararg sizes:Long):List<FileMeta> {
            val source=sizes.mapIndexed{i,n->FileMeta("size-$i.bin",n,"application/octet-stream","0".repeat(64))}
            return wire.decodeFromString<List<FileMeta>>(wire.encodeToString(source)).also{checkManifest(it)}
        }
        assertEquals(limit, SHARE_MAX_BYTES)
        for (files in listOf(manifest(limit),manifest(limit-1,1))) {
            val cursors=files.map{FileCursor(it.size,true)}
            assertEquals(limit,validateCursors(files,wire.decodeFromString(wire.encodeToString(cursors))).sumOf{it.offset})
        }
        assertThrows(IllegalArgumentException::class.java){manifest(limit+1)}
        assertThrows(IllegalArgumentException::class.java){manifest(limit,1)}
        assertThrows(IllegalArgumentException::class.java){validateCursors(manifest(limit),listOf(FileCursor(limit+1,false)))}
    }
}
