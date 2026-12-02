package dev.localworkbench.phonebridge
import org.junit.Assert.*
import org.junit.Test
class FileNetworkTest {
    @Test fun prefersCommonBandsInOrder(){
        assertEquals(listOf(6,5,0),ShareRadio.order(3 and 3))
        assertEquals(listOf(5,0),ShareRadio.order(3 and 1))
        assertEquals(listOf(0),ShareRadio.order(3 and 0))
        assertEquals(listOf(6,0),ShareRadio.order(2))
    }
    @Test fun defaultIsAskAndCanBeDisabled(){
        val p=wire.decodeFromString<Prefs>("{}")
        assertTrue(p.internetFileHandoff);assertEquals(MobileFiles.ASK,p.mobileFiles)
        for(v in MobileFiles.entries){val changed=p.copy(internetFileHandoff=false,mobileFiles=v);assertEquals(changed,wire.decodeFromString<Prefs>(wire.encodeToString(changed)))}
    }
}
