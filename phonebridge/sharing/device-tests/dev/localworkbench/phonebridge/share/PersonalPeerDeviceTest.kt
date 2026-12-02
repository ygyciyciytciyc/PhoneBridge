package dev.localworkbench.phonebridge.share

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses only synthetic coordinates. The optional host fixture copies SDP between two USB devices. */
@RunWith(AndroidJUnit4::class) class PersonalPeerDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun directDataChannelCarriesPointAndImmediateStop()=runBlocking {
        val role=InstrumentationRegistry.getArguments().getString("peerRole","local")
        val app=context.applicationContext as SharingApplication
        val network=LocationNetwork.valueOf(InstrumentationRegistry.getArguments().getString("network","AUTOMATIC"))
        val dir=File(context.cacheDir,"qa-direct-location").apply { mkdirs() }
        suspend fun awaitSignal(name:String):String=withTimeout(65_000) {
            val f=File(dir,name)
            while(!f.exists())delay(100)
            f.readText()
        }
        fun write(name:String,value:String) { File(dir,name+".tmp").apply { writeText(value);check(renameTo(File(dir,name))) } }
        val known=app.loadedPrefs().shareContacts
        val other=if(role=="local")null else {
            write("public.out",ShareKeys.publicKey)
            val pub=awaitSignal("public.in")
            known.single { it.key==pub }
        }
        fun signal(name:String,sdp:String) {
            val stats=sdp.lineSequence().filter { it.startsWith("a=candidate:") }.groupingBy { line ->
                val t=line.trim().split(Regex("\\s+"));(t.getOrNull(t.indexOf("typ")+1) ?: "unknown")+if(t.getOrNull(4)?.contains(':')==true)"-v6" else "-v4"
            }.eachCount()
            android.util.Log.i("PhoneBridgePeerQA","Synthetic connection candidate counts "+stats)
            assertFalse(sdp.contains(" typ relay"))
            assertTrue(sdp.contains("m=application"));assertFalse(sdp.contains("m=audio"));assertFalse(sdp.contains("m=video"))
            val invitation=LocationInvitation.encode(requireNotNull(other),obj("sdp" to sdp))
            assertFalse(invitation.contains("a=candidate:"));write(name,invitation)
        }
        suspend fun readInvite(name:String):String {
            val text=awaitSignal(name)
            assertTrue(runCatching { LocationInvitation.decode(text,emptyList()) }.isFailure)
            val changed=text.dropLast(10)+(if(text[text.length-10]=='A')"B" else "A")+text.takeLast(9)
            assertTrue(runCatching { LocationInvitation.decode(changed,known) }.isFailure)
            val (peer,msg)=LocationInvitation.decode(text,known);assertEquals(other?.key,peer.key);return msg.s("sdp")
        }
        val channelOpened=CompletableDeferred<Unit>();val done=CompletableDeferred<Unit>()
        val resources=mutableListOf<LocationPeer>()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        suspend fun peer(sender:Boolean):LocationPeer=withContext(Dispatchers.Main) {
            lateinit var endpoint:LocationPeer
            endpoint=LocationPeer(context,scope,{ if(sender)channelOpened.complete(Unit) },{
                val op=it.s("op")
                if(sender && op=="point-ok") { assertTrue(endpoint.send(obj("op" to "stop"))) }
                if(sender && op=="stopped")done.complete(Unit)
                if(!sender && op=="point" && it.s("lat")=="0.125" && it.s("lon")=="-0.25")
                    assertTrue(endpoint.send(obj("op" to "point-ok")))
                if(!sender && op=="stop") {
                    assertTrue(endpoint.send(obj("op" to "stopped"))); if(role=="answer")done.complete(Unit)
                }
            },{},network=network);resources.add(endpoint);endpoint
        }
        try {
            val sender=if(role!="answer")peer(true) else null
            val receiver=if(role!="offer")peer(false) else null
            val localOffer=sender?.let { withContext(Dispatchers.Main){it.offer()} }
            if(role=="offer")signal("offer.out",localOffer!!)
            val localAnswer=receiver?.let { val offer=localOffer ?: readInvite("offer.in");withContext(Dispatchers.Main){it.answer(offer)} }
            if(role=="answer")signal("answer.out",localAnswer!!)
            if(sender!=null) {
                val answer=localAnswer ?: readInvite("answer.in")
                withContext(Dispatchers.Main){sender.finish(answer)}
                withTimeout(40_000){channelOpened.await()}
                assertTrue(withContext(Dispatchers.Main){sender.send(obj("op" to "point","lat" to 0.125,"lon" to -0.25))})
            }
            withTimeout(40_000){done.await()}
            val path=withContext(Dispatchers.Main){resources.first().pathTypes()};assertNotNull(path)
            assertTrue(path!!.second in setOf("host","srflx","prflx"))
            if(network!=LocationNetwork.AUTOMATIC)assertEquals(network.name.lowercase(),path.first)
            android.util.Log.i("PhoneBridgePeerQA","Verified "+path.first+" type "+path.second+" with synthetic point and stop")
            delay(700)
        } finally {
            withContext(Dispatchers.Main){ resources.forEach { it.close() } };scope.cancel()
            if(role!="local")dir.listFiles()?.forEach { it.delete() }
        }
    }
}
