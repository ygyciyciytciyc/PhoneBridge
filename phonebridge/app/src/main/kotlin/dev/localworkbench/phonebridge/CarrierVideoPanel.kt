package dev.localworkbench.phonebridge

import android.Manifest.permission.CAMERA
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.telecom.VideoProfile
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream

@Composable
fun CarrierVideoPanel(activity:MainActivity, id:String) {
    val app=activity.app
    val call=app.telecom[id]?:return
    val video=call.videoCall?:return
    var display by remember(id){mutableStateOf<SurfaceView?>(null)}
    var sharing by remember(id){mutableStateOf(false)}
    var camera by remember(id){mutableStateOf<String?>(null)}
    val link by app.link.ui.collectAsState()
    fun stopCamera() {
        runCatching { video.setCamera(null)
            video.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_RX_ENABLED)) }
        camera=null
    }
    fun enableCamera(front:Boolean) {
        if(!app.permissions.has(CAMERA)){activity.permissions(CAMERA);return}
        val cm=activity.getSystemService(CameraManager::class.java)
        val facing=if(front)CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val selected=runCatching { cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==facing } }.getOrNull()
        if(selected==null){ app.notice.value="This camera is unavailable.";return }
        if(!call.details.can(android.telecom.Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_TX)) {
            app.notice.value="This carrier call does not support handset video.";return
        }
        runCatching { video.setCamera(selected);video.requestCameraCapabilities()
            video.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_BIDIRECTIONAL));camera=selected }
            .onFailure { app.notice.value="Samsung Phone could not enable this camera." }
    }
    DisposableEffect(video) {
        onDispose {
            runCatching { video.setDisplaySurface(null) }
            if(camera!=null)stopCamera()
            if(app.link.authenticated)app.link.send(Frame("call.video.stopped",obj("callId" to id)))
        }
    }
    AndroidView(factory={ ctx-> SurfaceView(ctx).apply {
        display=this
        holder.addCallback(object:SurfaceHolder.Callback {
            override fun surfaceCreated(h:SurfaceHolder){video.setDisplaySurface(h.surface)}
            override fun surfaceChanged(h:SurfaceHolder,format:Int,width:Int,height:Int){video.setDisplaySurface(h.surface)}
            override fun surfaceDestroyed(h:SurfaceHolder){video.setDisplaySurface(null)}
        })
    } },modifier=Modifier.fillMaxWidth().aspectRatio(16f/9))
    Text(if(camera!=null)"Handset camera on" else "Handset camera off")
    Row { TextButton(onClick={enableCamera(true)}){Text("Front camera")}
        TextButton(onClick={enableCamera(false)}){Text("Rear camera")}
        if(camera!=null)TextButton(onClick=::stopCamera){Text("Turn off")} }
    if(link.authenticated) TextButton(onClick={sharing=!sharing}) { Text(if(sharing)"Stop sharing incoming video" else "Share incoming video with desktop") }
    LaunchedEffect(sharing,link.authenticated,display) {
        if(!sharing || !link.authenticated) { sharing=false;return@LaunchedEffect }
        val view=display?:return@LaunchedEffect
        val handler=Handler(Looper.getMainLooper())
        try {
            while(isActive && app.telecom[id]===call && view.holder.surface.isValid) {
                val bitmap=Bitmap.createBitmap(320,180,Bitmap.Config.ARGB_8888)
                val result=CompletableDeferred<Int>()
                // Copy only the carrier's incoming-video surface. Android rejects protected surfaces.
                PixelCopy.request(view,bitmap,{ code->result.complete(code) },handler)
                val copied=result.await()
                try {
                    if(copied==PixelCopy.SUCCESS) {
                        val jpeg=withContext(Dispatchers.Default){ ByteArrayOutputStream().use { out->
                            bitmap.compress(Bitmap.CompressFormat.JPEG,65,out);out.toByteArray() } }
                        app.link.videoFrame(id,jpeg)
                    } else if(copied!=PixelCopy.ERROR_SOURCE_NO_DATA) {
                        app.notice.value="This carrier video surface cannot be shared.";sharing=false;break
                    }
                } finally { bitmap.recycle() }
                delay(420)
            }
        } catch(e:IllegalArgumentException){app.notice.value="Incoming video is unavailable.";sharing=false}
        finally { if(app.link.authenticated)app.link.send(Frame("call.video.stopped",obj("callId" to id))) }
    }
}
