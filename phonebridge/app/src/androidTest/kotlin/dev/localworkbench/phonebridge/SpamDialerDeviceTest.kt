package dev.localworkbench.phonebridge

import android.content.*
import android.os.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.telecomipc.CallWire as Wire
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Signed Binder integration fixture. Uses a single fictional pattern and restores its original state. */
@RunWith(AndroidJUnit4::class)
class SpamDialerDeviceTest {
    @Test fun signedCompanionReadsEditsAndPreviewsTheHandsetPolicy() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("spamDialer") == "true")
        val app = instrumentation.targetContext.applicationContext as Bridge
        // This direct fixture owns a subscription. The live paired integration uses the normal client instead.
        assumeTrue(!app.localDialer.ready.value)
        val token = UUID.randomUUID().toString()
        val thread = HandlerThread("spam-wire-test").apply { start() }
        val queue = LinkedBlockingQueue<Pair<Int, Bundle>>()
        val connected = LinkedBlockingQueue<IBinder>()
        val inbox = Messenger(Handler(thread.looper) { message ->
            if (message.arg1 == Wire.VERSION && message.data.getString("session") == token &&
                Wire.trustedUid(app, message.sendingUid, Wire.PHONE)) queue.offer(message.what to message.data)
            true
        })
        val service = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.offer(binder) }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        val intent = Intent().setComponent(ComponentName(Wire.PHONE, Wire.SERVICE))
        val bound = app.bindService(intent, service, Context.BIND_AUTO_CREATE)
        try {
            assertTrue(bound)
            val remote = Messenger(checkNotNull(connected.poll(4, TimeUnit.SECONDS)))
            val saved = mutableListOf<Pair<Int, Bundle>>()
            fun await(kind: Int, match: (Bundle) -> Boolean = { true }): Bundle {
                val until = SystemClock.elapsedRealtime() + 6000
                while (true) {
                    val index = saved.indexOfFirst { it.first == kind && match(it.second) }
                    if (index >= 0) return saved.removeAt(index).second
                    val msg = queue.poll((until - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                        ?: throw AssertionError("Missing dialer message $kind")
                    saved += msg
                }
            }
            fun command(type: String, payload: JSONObject = JSONObject()) {
                val id = UUID.randomUUID().toString()
                remote.send(Wire.message(Wire.COMMAND, token, inbox) {
                    putString("id",id); putString("type",type); putString("payload",payload.toString())
                    putLong("deadline",SystemClock.elapsedRealtime()+4500)
                })
                assertEquals("accepted", await(Wire.RESULT) { it.getString("id") == id }.getString("reason"))
            }
            remote.send(Wire.message(Wire.SUBSCRIBE, token, inbox))
            assertTrue(await(Wire.STATE).getBoolean(Wire.SPAM_CAPABILITY))
            val pattern = "+1202555018?"
            fun hasPattern(bundle: Bundle): Boolean {
                val rules = JSONObject(bundle.getString("policy")!!).getJSONArray("rules")
                return (0 until rules.length()).any { rules.getJSONObject(it).let { row ->
                    row.getString("kind") == "wildcard" && row.getString("value") == pattern
                } }
            }
            command("spam.get")
            val initial = await(Wire.SPAM_STATE) { it.containsKey("policy") }
            val existed = hasPattern(initial)
            fun rule(add: Boolean) = command("spam.rule", JSONObject().put("kind","wildcard").put("value",pattern).put("add",add))
            try {
                if (!existed) {
                    rule(true)
                    await(Wire.SPAM_STATE) { it.containsKey("policy") && hasPattern(it) }
                }
                command("spam.check",JSONObject().put("number","+12025550183"))
                assertTrue(await(Wire.SPAM_STATE) { it.containsKey("preview") }.getString("preview")!!.contains("Risk"))
                val fixture = InstrumentationRegistry.getArguments().getString("desktopSpamFixture")
                if (fixture != null) {
                    val id = UUID.fromString(fixture).toString()
                    val name = "phonebridge-qa-$id.txt"
                    val file = File(app.cacheDir, "desktop-spam-$id.json")
                    require(file.length() in 1..200_000)
                    val frames = JSONArray(file.readText())
                    require(frames.length() in 4..8)
                    fun sourceCount(b: Bundle): Int? {
                        val sources = JSONObject(b.getString("policy")!!).getJSONArray("sources")
                        return (0 until sources.length()).map(sources::getJSONObject)
                            .firstOrNull { it.getString("name") == name }?.getInt("count")
                    }
                    assertNull(sourceCount(initial))
                    try {
                        for (i in 0 until frames.length()) {
                            val frame = frames.getJSONObject(i)
                            val op = frame.getString("op")
                            val payload = frame.getJSONObject("payload")
                            val expected = when (i) {
                                0 -> "begin"
                                frames.length() - 1 -> "commit"
                                else -> "chunk"
                            }
                            assertEquals("spam.import.$expected", op)
                            if (i == 0) assertEquals(name, payload.getString("name"))
                            command(op, payload)
                        }
                        await(Wire.SPAM_STATE) { it.containsKey("policy") && sourceCount(it) == 2 }
                        instrumentation.sendStatus(0, Bundle().apply { putString("desktopSpam", "Two desktop-generated numbers committed on the handset") })
                    } finally {
                        command("spam.removeSource", JSONObject().put("name", name))
                        command("spam.get")
                        await(Wire.SPAM_STATE) { it.containsKey("policy") && sourceCount(it) == null }
                    }
                }
            } finally {
                if (!existed) {
                    rule(false)
                    await(Wire.SPAM_STATE) { it.containsKey("policy") && !hasPattern(it) }
                }
                remote.send(Wire.message(Wire.UNSUBSCRIBE, token, inbox))
            }
        } finally { if (bound) app.unbindService(service); thread.quitSafely() }
    }

}
