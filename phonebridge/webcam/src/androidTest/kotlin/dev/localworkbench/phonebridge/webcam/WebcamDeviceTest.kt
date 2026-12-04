package dev.localworkbench.phonebridge.webcam

import android.content.Intent
import android.os.Bundle
import android.util.Size
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebcamDeviceTest {
    @Test fun formatAndSessionCredentials() {
        val c=CaptureOptions()
        val supported=availableCodecs(c)
        assertTrue("This device needs at least one camera encoder for this check",supported.isNotEmpty())
        val secret=randomHex(12)
        assertEquals(24,secret.length)
        assertTrue(groupName(secret).matches(Regex("DIRECT-[0-9A-F]{2}-PBCAM[0-9A-F]{12}")))
        assertNotEquals(proof(secret,"wifi"),proof(secret,"ssid"))
        InstrumentationRegistry.getInstrumentation().sendStatus(1,Bundle().apply {
            putString("hardwareEncoders",supported.joinToString(","){it.name})
        })
    }
    @Test fun streamForDesktop() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("physical")=="true")
        val inst=InstrumentationRegistry.getInstrumentation()
        val size = Size.parseSize(args.getString("size", "1280x720"))
        val cfg=CaptureOptions(size=size, fps=args.getString("fps", "30").toInt(), cameraX=args.getString("camera","CameraX")=="CameraX",
            codec=Codec.valueOf(args.getString("codec","H264")),video=args.getString("video","true")=="true",
            audio=args.getString("audio","true")=="true",front=args.getString("front","false")=="true")
        val supported=availableCodecs(cfg)
        if(cfg.video && cfg.codec !in supported) {
            inst.sendStatus(1,Bundle().apply { putString("unsupported",cfg.codec.name);putString("available",supported.joinToString(","){it.name}) })
            return
        }
        val ctx=inst.targetContext
        val intent=Intent(ctx,WebcamActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity=inst.startActivitySync(intent) as WebcamActivity
        val old=activity.options
        try {
            inst.runOnMainSync { activity.options=cfg; activity.begin() }
            var announced=false
            var streamed=false
            val until=SystemClock.elapsedRealtime()+125000
            while(SystemClock.elapsedRealtime()<until) {
                var stage=""; var details=""; var message=""
                inst.runOnMainSync { stage=activity.stage;details=activity.invitation;message=activity.message }
                if(!announced && details.isNotEmpty()) {
                    inst.sendStatus(1,Bundle().apply { putString("webcamInvitation",details) })
                    announced=true
                }
                if(stage=="Streaming" && !streamed) {
                    if (cfg.video) {
                        inst.runOnMainSync { activity.setVideoBitrate(2) }
                        inst.sendStatus(1, Bundle().apply { putString("liveBitrateMbps","2") })
                    }
                    streamed=true
                }
                if(stage=="Ready") { assertTrue(message,streamed);return }
                Thread.sleep(150)
            }
            fail("Timed out waiting for the desktop to finish the hardware check")
        } finally {
            inst.runOnMainSync { activity.stopSession();activity.options=old;activity.finish() }
        }
    }
}
