package dev.localworkbench.phone

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.widget.ImageView
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.*

@Composable
internal fun DialerBackdrop(style: DialerStyle, unavailable: () -> Unit) {
    val kind = style.backdrop
    val owner = LocalLifecycleOwner.current
    var resumed by remember(owner) { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, _ -> resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val motion = resumed && ValueAnimator.areAnimatorsEnabled()
    val background = when (kind) {
        Backdrop.WALLPAPER -> Color.Transparent
        Backdrop.THEME -> MaterialTheme.colorScheme.background
        else -> Color.Black
    }
    Box(Modifier.fillMaxSize().background(background)) {
        when (kind) {
            Backdrop.AURORA -> Aurora(style.accent, motion)
            Backdrop.IMAGE -> style.image?.let { key(it) { ImageBackdrop(it.toUri(), motion, unavailable) } }
            Backdrop.VIDEO -> style.video?.let { key(it) {
                AndroidView(factory = { c -> MutedVideo(c, it.toUri(), unavailable) },
                    modifier = Modifier.fillMaxSize(), update = { v -> v.setPlaying(motion) },
                    onRelease = { v -> v.release() })
            } }
            else -> Unit
        }
        if (kind != Backdrop.BLACK && kind != Backdrop.THEME) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = style.dim / 100f)))
        }
    }
}

@Composable
private fun Aurora(accent: Color, motion: Boolean) {
    val phase = if (motion) {
        val cycle = rememberInfiniteTransition(label = "Aurora")
        cycle.animateFloat(0f, (2 * PI).toFloat(),
            infiniteRepeatable(tween(20_000, easing = LinearEasing)), label = "Light movement")
    } else remember { mutableFloatStateOf(0f) }
    Canvas(Modifier.fillMaxSize()) {
        val t = phase.value
        val w = size.width
        val h = size.height
        drawRect(Color(0xff06101b))
        fun glow(x: Float, y: Float, radius: Float, color: Color) {
            drawRect(Brush.radialGradient(listOf(color, Color.Transparent), Offset(w * x, h * y), h * radius))
        }
        glow(.12f + .16f * sin(t), .30f, .52f, lerp(accent, Color(0xff36e6be), .6f).copy(alpha = .8f))
        glow(.78f, .63f + .13f * cos(t), .47f, Color(0xff2762bc).copy(alpha = .84f))
        val ribbon = Path().apply {
            moveTo(-.1f*w, (.33f + .10f*sin(t))*h)
            cubicTo(.26f*w,.10f*h, .55f*w,(.68f+.12f*cos(t))*h, 1.15f*w,.25f*h)
            cubicTo(.57f*w,.78f*h, .18f*w,.27f*h, -.1f*w,.52f*h)
            close()
        }
        drawPath(ribbon, Brush.linearGradient(listOf(Color.Transparent, accent.copy(alpha = .38f), Color.Transparent),
            Offset(0f,.2f*h), Offset(w,.63f*h)))
    }
}

@Composable
private fun ImageBackdrop(uri: Uri, motion: Boolean, unavailable: () -> Unit) {
    val ctx = LocalContext.current
    val latestError by rememberUpdatedState(unavailable)
    var image by remember(uri) { mutableStateOf<Drawable?>(null) }
    LaunchedEffect(uri) {
        image = withContext(Dispatchers.IO) {
            runCatching {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(ctx.contentResolver, uri)) { decoder, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    val scale = min(1f, 1920f / max(w, h))
                    if (scale < 1f) decoder.setTargetSize(max(1, (w * scale).roundToInt()), max(1, (h * scale).roundToInt()))
                }.also { if (it is AnimatedImageDrawable) it.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE }
            }.getOrNull()
        }
        if (image == null) latestError()
    }
    AndroidView(factory = { c -> ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP } },
        modifier = Modifier.fillMaxSize(), update = { view ->
            if (view.drawable !== image) view.setImageDrawable(image)
            (image as? Animatable)?.let { if (motion && !it.isRunning) it.start() else if (!motion && it.isRunning) it.stop() }
        }, onRelease = { view -> (view.drawable as? Animatable)?.stop(); view.setImageDrawable(null) })
}

@SuppressLint("ViewConstructor") // Created by AndroidView with the user's selected document.
private class MutedVideo(context: Context, private val uri: Uri, private val unavailable: () -> Unit) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var ready = false
    private var playing = false
    init { surfaceTextureListener = this }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        release()
        val output = Surface(texture)
        surface = output
        val media = MediaPlayer()
        player = media
        runCatching {
            media.setSurface(output)
            media.setVolume(0f, 0f)
            media.isLooping = true
            media.setOnVideoSizeChangedListener { _, w, h -> crop(w, h) }
            media.setOnPreparedListener {
                if (player === it) {
                    it.trackInfo.forEachIndexed { index, track ->
                        if (track.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) runCatching { it.deselectTrack(index) }
                    }
                    ready = true
                    if (playing) it.start() else it.seekTo(0L, MediaPlayer.SEEK_CLOSEST)
                }
            }
            media.setOnErrorListener { failed, _, _ ->
                if (player === failed) { release(); unavailable() }
                true
            }
            media.setDataSource(context, uri)
            media.prepareAsync()
        }.onFailure { release(); unavailable() }
    }
    fun setPlaying(value: Boolean) {
        playing = value
        val media = player ?: return
        if (ready && media.isPlaying != value) { if (value) media.start() else media.pause() }
    }
    private fun crop(videoWidth: Int, videoHeight: Int) {
        if (minOf(width, height, videoWidth, videoHeight) <= 0) return
        val ratio = (videoWidth.toFloat() / videoHeight) / (width.toFloat() / height)
        setTransform(Matrix().apply { setScale(max(1f, ratio), max(1f, 1f / ratio), width / 2f, height / 2f) })
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        if (ready) player?.let { crop(it.videoWidth, it.videoHeight) }
    }
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { release(); return true }
    fun release() {
        ready = false
        player?.release()
        player = null
        surface?.release()
        surface = null
    }
}
