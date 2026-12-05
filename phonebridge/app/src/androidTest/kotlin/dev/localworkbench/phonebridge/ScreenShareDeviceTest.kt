package dev.localworkbench.phonebridge

import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ScreenShareDeviceTest {
    @Test fun realEncoderAndGestureBounds() {
        val frames = ArrayBlockingQueue<ByteArray>(4)
        assertEquals(720 to 1600, screenVideoSize(1080, 2400))
        ScreenEncoder(320, 240, { kind, bytes ->
            if (kind == 'K') frames.offer(bytes)
            true
        }, {}).use { encoder ->
            repeat(3) {
                val canvas = encoder.surface.lockCanvas(null)
                canvas.drawColor(Color.rgb(35 + it * 35, 95, 175))
                encoder.surface.unlockCanvasAndPost(canvas)
                Thread.sleep(25)
            }
            val key = frames.poll(4, TimeUnit.SECONDS)
            assertNotNull("H.264 key frame missing", key)
            assertTrue(key!!.size > 32 && key[0] == 0.toByte() && key[1] == 0.toByte())
        }
        val bounds = Rect(0, 0, 320, 600)
        assertEquals(2, screenGesture(JSONObject("""{"duration":120,"strokes":[[[0.2,0.4],[0.3,0.4]],[[0.8,0.4],[0.7,0.4]]]}"""), bounds)?.strokeCount)
        assertNull(screenGesture(JSONObject("""{"duration":40,"strokes":[[[1.5,0]]]}"""), bounds))
    }
}
