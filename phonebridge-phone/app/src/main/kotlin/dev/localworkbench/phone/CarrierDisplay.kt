package dev.localworkbench.phone

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.telecom.InCallService.VideoCall
import android.view.Surface
import java.io.ByteArrayOutputStream

/** Owns the carrier's single remote display surface and restores the handset on disconnect. */
class CarrierDisplay(private val app: PhoneApp) {
    private val main = Handler(Looper.getMainLooper())
    private val phone = mutableMapOf<String, Pair<VideoCall, Surface>>()
    private var output: Output? = null
    private class Output(val entry: Entry, val video: VideoCall, val reader: ImageReader, val worker: HandlerThread) {
        @Volatile var lastFrame = SystemClock.elapsedRealtime()
        @Volatile var queued = false
    }

    fun phoneSurface(id: String, video: VideoCall, surface: Surface?) {
        if (surface != null) phone[id] = video to surface
        else if (phone[id]?.first === video) phone.remove(id)
        if (output?.video !== video) runCatching { video.setDisplaySurface(surface) }
    }

    fun select(entry: Entry?) {
        val video = entry?.call?.videoCall
        if (output?.let { it.video === video && it.entry.id == entry?.id } == true) return
        close()
        if (entry == null || video == null) return
        val ratio = app.calls.peerAspects[entry.id] ?: (16f/9f)
        fun even(value: Float) = (value.toInt().coerceIn(2, 640) / 2) * 2
        val width = even(if (ratio >= 1) 640f else 640f * ratio)
        val height = even(if (ratio >= 1) 640f / ratio else 640f)
        val reader = try { ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3) }
            catch (_: RuntimeException) { failed(entry.id); return }
        val worker = HandlerThread("Incoming carrier video").apply { start() }
        val next = Output(entry, video, reader, worker)
        output = next
        var sampled = 0L
        reader.setOnImageAvailableListener({ source ->
            try {
                source.acquireLatestImage()?.use { frame ->
                    val now = SystemClock.elapsedRealtime()
                    if (next.queued || now - sampled < 100) return@use
                    sampled = now
                    val jpeg = encodeIncomingFrame(frame) ?: return@use
                    next.queued = true
                    main.post {
                        if (output === next) {
                            next.lastFrame = SystemClock.elapsedRealtime()
                            app.localCalls?.preview(entry, jpeg)
                        }
                        next.queued = false
                    }
                }
            } catch (_: RuntimeException) { main.post { if (output === next) failed(entry.id) } }
        }, Handler(worker.looper))
        try { video.setDisplaySurface(reader.surface) }
        catch (_: RuntimeException) { failed(entry.id); return }
        main.postDelayed(timeout, 8000)
    }

    private val timeout = object : Runnable {
        override fun run() {
            val current = output ?: return
            val remaining = current.lastFrame + 8000 - SystemClock.elapsedRealtime()
            if (remaining <= 0) failed(current.entry.id) else main.postDelayed(this, remaining)
        }
    }

    private fun failed(id: String) {
        close()
        app.localCalls?.stopPreview(id, "The carrier has not supplied readable incoming video")
    }

    fun close() {
        val old = output ?: return
        output = null
        main.removeCallbacks(timeout)
        val handset = phone[old.entry.id]?.takeIf { it.first === old.video && it.second.isValid }?.second
        runCatching { old.video.setDisplaySurface(handset) }
        old.reader.setOnImageAvailableListener(null, null)
        Handler(old.worker.looper).post { old.reader.close(); old.worker.quitSafely() }
    }
}

/** Android YUV planes can be padded, interleaved or cropped by the video provider. */
internal fun encodeIncomingFrame(frame: Image): ByteArray? {
    if (frame.format != ImageFormat.YUV_420_888 || frame.planes.size != 3) return null
    val crop = frame.cropRect
    val w = crop.width() and -2
    val h = crop.height() and -2
    if (w !in 2..640 || h !in 2..640) return null
    val nv21 = ByteArray(w * h * 3 / 2)
    for ((planeIndex, plane) in frame.planes.withIndex()) {
        val chroma = planeIndex != 0
        val divisor = if (chroma) 2 else 1
        val src = plane.buffer.duplicate()
        val base = src.position() + crop.top / divisor * plane.rowStride + crop.left / divisor * plane.pixelStride
        for (row in 0 until h/divisor) {
            val start = base + row * plane.rowStride
            if (!chroma && plane.pixelStride == 1) {
                src.position(start); src.get(nv21, row*w, w)
            } else {
                val dest = if (chroma) w*h + row*w + (if (planeIndex == 1) 1 else 0) else row*w
                for (col in 0 until w/divisor) nv21[dest + col*divisor] = src.get(start + col*plane.pixelStride)
            }
        }
    }
    val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
    for (quality in intArrayOf(72, 48, 30)) {
        val out = ByteArrayOutputStream()
        if (yuv.compressToJpeg(Rect(0,0,w,h), quality, out) && out.size() in 1..88000) return out.toByteArray()
    }
    return null
}
