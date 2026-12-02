package dev.localworkbench.phone

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.media.ImageWriter
import android.os.Bundle
import android.os.ParcelUuid
import android.telecom.CallEndpoint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarrierMediaTest {
    @Test fun desktopVoiceSelectsOnlyTheUnambiguousPairedEndpoint() {
        fun endpoint(name: String, kind: Int) = CallEndpoint(name, kind, ParcelUuid(java.util.UUID.randomUUID()))
        val pc = endpoint("Test PC", CallEndpoint.TYPE_BLUETOOTH)
        val other = endpoint("Earbuds", CallEndpoint.TYPE_BLUETOOTH)
        val speaker = endpoint("Test PC", CallEndpoint.TYPE_SPEAKER)
        val available = listOf(other, speaker, pc)
        assertEquals(pc, desktopEndpoint(available, "  TEST PC "))
        assertNull(desktopEndpoint(available, ""))
        assertNull(desktopEndpoint(available, "Absent PC"))
        assertNull(desktopEndpoint(available + endpoint("Test PC", CallEndpoint.TYPE_BLUETOOTH), "Test PC"))
    }

    @Test fun incomingSurfaceDeliversRealPixels() {
        val width=320; val height=180
        ImageReader.newInstance(width,height,ImageFormat.YUV_420_888,3).use { reader ->
            ImageWriter.newInstance(reader.surface,2).use { writer ->
                val input=writer.dequeueInputImage()
                for ((i,plane) in input.planes.withIndex()) {
                    val cols=if(i==0)width else width/2
                    val rows=if(i==0)height else height/2
                    for(y in 0 until rows) for(x in 0 until cols) {
                        val value=if(i!=0)128 else if(x<cols/2)36 else 210
                        plane.buffer.put(y*plane.rowStride+x*plane.pixelStride,value.toByte())
                    }
                }
                writer.queueInputImage(input)
                requireNotNull(reader.acquireNextImage()).use { received ->
                    val jpeg=requireNotNull(encodeIncomingFrame(received))
                    val bitmap=BitmapFactory.decodeByteArray(jpeg,0,jpeg.size)
                    assertEquals(width,bitmap.width); assertEquals(height,bitmap.height)
                    assertTrue(android.graphics.Color.red(bitmap.getPixel(240,90)) -
                        android.graphics.Color.red(bitmap.getPixel(80,90)) > 150)
                    bitmap.recycle()
                }
            }
        }
    }

    @Test fun reportDefaultDeviceMediaCapabilities() {
        val inst=InstrumentationRegistry.getInstrumentation()
        val app=inst.targetContext.applicationContext as PhoneApp
        val cm=app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val external=cm.cameraIdList.count {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_EXTERNAL
        }
        inst.sendStatus(0,Bundle().apply {
            putString("PhoneBridgeMedia","defaultDialer="+app.role()+
                " externalCameras="+external+
                " callAudioInterception="+app.granted("android.permission.CALL_AUDIO_INTERCEPTION")+
                " externalCameraInjection="+app.granted("android.permission.CAMERA_INJECT_EXTERNAL_CAMERA")+
                " virtualDeviceCreation="+app.granted("android.permission.CREATE_VIRTUAL_DEVICE"))
        })
    }
}
