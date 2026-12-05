package dev.localworkbench.phonebridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.projection.MediaProjection
import android.os.Bundle
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal fun screenVideoSize(width: Int, height: Int): Pair<Int, Int> {
    require(width > 0 && height > 0)
    val scale = minOf(1.0, 1600.0 / maxOf(width, height))
    fun aligned(value: Int) = ((value * scale / 16).roundToInt() * 16).coerceAtLeast(16)
    return aligned(width) to aligned(height)
}

// MediaCodec produces complete Annex B access units. Every key frame includes the parameter
// sets so a slow renderer can discard inter frames and recover without replaying old video.
internal class ScreenEncoder(width: Int, height: Int, private val send: (Char, ByteArray) -> Boolean,
                             private val failed: () -> Unit) : AutoCloseable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    @Volatile private var running = true
    private val worker: Thread
    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
        }
        var created: Surface? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            created = codec.createInputSurface()
            codec.start()
            surface = created
        } catch (e: Exception) {
            created?.release()
            codec.release()
            throw e
        }
        worker = Thread(::drain, "PhoneBridge-screen-encoder").apply { start() }
    }
    private fun ByteBuffer.bytes() = ByteArray(remaining()).also { get(it) }
    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var headers = byteArrayOf()
        var needsKey = true
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    headers = (f.getByteBuffer("csd-0")?.bytes() ?: byteArrayOf()) +
                        (f.getByteBuffer("csd-1")?.bytes() ?: byteArrayOf())
                }
                if (index < 0) continue
                try {
                    if (info.size == 0) continue
                    val data = codec.getOutputBuffer(index) ?: continue
                    data.position(info.offset)
                    data.limit(info.offset + info.size)
                    when {
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> headers = data.bytes()
                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> needsKey = !send('K', headers + data.bytes())
                        !needsKey -> if (!send('V', data.bytes())) { needsKey = true; requestKey() }
                    }
                } finally { codec.releaseOutputBuffer(index, false) }
            }
        } catch (_: Exception) { if (running) failed() }
    }
    fun requestKey() {
        if (running) runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }
    override fun close() {
        running = false
        worker.join()
        runCatching { codec.stop() }
        codec.release()
        surface.release()
    }
}

internal class ScreenAudio(context: Context, projection: MediaProjection,
    private val send: (Char, ByteArray) -> Boolean, private val failed: () -> Unit) : AutoCloseable {
    private val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
    // The projection has a separate Android consent grant. Revocation during creation falls back to video.
    @android.annotation.SuppressLint("MissingPermission")
    private val record = run {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw SecurityException("Playback capture permission is required")
        AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(15360, AudioRecord.getMinBufferSize(48000, format.channelMask, format.encoding)))
            .setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()).build()
    }
    @Volatile private var running = true
    private val worker: Thread
    init {
        try {
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (e: Exception) { record.release(); throw e }
        worker = Thread({
            val samples = ByteArray(3840) // 20 ms of stereo PCM
            try {
                while (running) {
                    val size = record.read(samples, 0, samples.size)
                    check(size > 0)
                    if (running) send('A', samples.copyOf(size))
                }
            } catch (_: Exception) { if (running) failed() }
        }, "PhoneBridge-playback-capture").apply { start() }
    }
    override fun close() {
        running = false
        runCatching { record.stop() }
        worker.join()
        record.release()
    }
}
