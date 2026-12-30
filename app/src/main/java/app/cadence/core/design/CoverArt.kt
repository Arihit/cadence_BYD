@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.cadence.core.design

import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import app.cadence.LocalContainer
import app.cadence.core.theme.LocalMonochrome
import app.cadence.core.theme.LocalReduceMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** True while the full-screen Now Playing sheet covers the underlying page. */
val LocalPlayerExpanded = compositionLocalOf { false }

/**
 * A cover that can move. With a [motion] video it loops that (muted); without one it animates the
 * procedural artwork itself. Falls back to the static image when motion covers are off or
 * [animate] is false. The static image always sits underneath, so there is never a blank frame.
 */
@Composable
fun CoverArt(
    key: String,
    colors: List<String>,
    motion: String?,
    animate: Boolean,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    coverUrl: String? = null,
) {
    val c = LocalContainer.current
    val settings by c.settings.state.collectAsStateWithLifecycle()
    val showVideo = settings.motionCovers
    val showProcedural = settings.motionCovers && !LocalReduceMotion.current
    Box(modifier.aspectRatio(1f).clip(shape)) {
        // Real cover art when the backend has one; procedural art is the base/fallback.
        Artwork(key, colors, Modifier.fillMaxSize(), androidx.compose.ui.graphics.RectangleShape, coverUrl = coverUrl)
        if (!showVideo) return@Box
        val uri = c.repository.motionUri(motion)
        if (uri != null) VideoCover(uri, playing = animate, Modifier.fillMaxSize())
        // Don't animate procedural shapes on top of a real photo.
        else if (coverUrl == null && showProcedural) ProceduralCover(key, colors, running = animate, Modifier.fillMaxSize())
    }
}

/**
 * Muted looping video on a TextureView (so the monochrome filter can apply to it). Fades in on first
 * frame, caps resolution/bitrate for car GPUs, and pauses asynchronously on `ON_PAUSE` without
 * blocking the main thread on `clearVideoSurface()` during Home transitions.
 */
@Composable
private fun VideoCover(uri: String, playing: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val windowResumed = app.cadence.core.theme.LocalWindowResumed.current
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var stoppedForNav by remember(uri) { mutableStateOf(false) }
    var ready by remember(uri) { mutableStateOf(false) }
    val player = remember(uri) {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_500, 3_000, 500, 1_000)
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()
            .apply {
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setMaxVideoSize(360, 360)
                    .setMaxVideoBitrate(1_000_000)
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                setMediaItem(MediaItem.fromUri(uri))
                repeatMode = Player.REPEAT_MODE_ONE
                volume = 0f
                prepare()
            }
    }
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener { override fun onRenderedFirstFrame() { ready = true } }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (stoppedForNav) {
                        stoppedForNav = false
                        player.prepare()
                    }
                }
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE -> {
                    resumed = false
                    player.playWhenReady = false
                    player.pause()
                }
                Lifecycle.Event.ON_STOP -> {
                    resumed = false
                    player.playWhenReady = false
                    player.pause()
                    // Only release hardware video codec when this route was pushed to the NavHost
                    // backstack while the app is still in the foreground — never during Home exit.
                    if (app.cadence.core.theme.AppForeground.resumed) {
                        stoppedForNav = true
                        player.stop()
                    }
                }
                else -> Unit
            }
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.stop()
            player.release()
        }
    }
    LaunchedEffect(player, playing, resumed, windowResumed) {
        val shouldPlay = playing && resumed && windowResumed
        player.playWhenReady = shouldPlay
        if (!shouldPlay) player.pause()
    }
    val alpha by animateFloatAsState(if (ready) 1f else 0f, tween(300), label = "video")
    val mono = LocalMonochrome.current
    PlayerSurface(
        player = player,
        surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
        modifier = modifier
            .let { if (alpha < 0.999f) it.graphicsLayer { this.alpha = alpha } else it }
            .monochrome(mono),
    )
}

/** The grayscale `RenderEffect`; null before Android 12, where [monochrome] desaturates instead. */
private val grayscaleEffect by lazy {
    if (app.cadence.core.theme.ApiCompat.supportsRenderEffect()) {
        val m = android.graphics.ColorMatrix().apply { setSaturation(0f) }
        RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(m)).asComposeRenderEffect()
    } else null
}

/** Saturation zero, as a Compose colour filter. Unlike `RenderEffect` this works on every API. */
private val desaturate = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/**
 * Draws its content with the colour drained out when [enabled].
 *
 * Monochrome used to need `RenderEffect`, which is Android 12, so on anything older the theme went
 * monochrome and the artwork stayed in full colour -- the one part of the screen that did not
 * follow the setting. Below Android 12 the content is drawn into a layer with a saturation-zero
 * colour filter instead, which every version has. The result is the same image; only the path
 * differs.
 */
private fun Modifier.monochrome(enabled: Boolean): Modifier = when {
    !enabled -> this
    grayscaleEffect != null -> this.graphicsLayer { renderEffect = grayscaleEffect }
    else -> this.drawWithContent {
        drawIntoCanvas { canvas ->
            val paint = Paint().apply { colorFilter = desaturate }
            canvas.saveLayer(Rect(Offset.Zero, size), paint)
            drawContent()
            canvas.restore()
        }
    }
}

/**
 * The procedural cover, alive: the gradient slowly turns and the two shapes drift, breathe and spin.
 * One Canvas redraws per frame from a single clock; nothing recomposes.
 */
@Composable
private fun ProceduralCover(key: String, colors: List<String>, running: Boolean, modifier: Modifier) {
    val specs = remember(key) { ArtworkRenderer.specs(key) }
    val paths = remember(key) { specs.map { ArtworkRenderer.unitPath(it.shape).asComposePath() } }
    val pal = remember(colors) { ArtworkRenderer.palette(colors).map(::Color) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> resumed = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val reduceMotion = LocalReduceMotion.current
    val windowResumed = app.cadence.core.theme.LocalWindowResumed.current
    val time = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running, resumed, windowResumed, reduceMotion) {
        if (!running || !resumed || !windowResumed || reduceMotion) return@LaunchedEffect
        var last = 0L
        while (true) withFrameNanos { now ->
            if (last != 0L) time.floatValue += (now - last) / 1e9f
            last = now
        }
    }
    val mono = LocalMonochrome.current
    Canvas(modifier.monochrome(mono)) {
        val t = time.floatValue
        val s = size.minDimension
        // Gradient direction orbits once every ~40 s.
        val a = (t / 40f) * 2 * PI.toFloat()
        val dx = cos(a) * s / 2
        val dy = sin(a) * s / 2
        drawRect(Brush.linearGradient(listOf(pal[0], pal[1]), Offset(s / 2 - dx, s / 2 - dy), Offset(s / 2 + dx, s / 2 + dy)))
        specs.forEachIndexed { i, spec ->
            val phase = t * (0.25f + 0.1f * i) + i * 1.7f
            val drift = s * 0.035f
            translate(s * spec.cx + sin(phase) * drift, s * spec.cy + cos(phase * 0.8f) * drift) {
                rotate(spec.rotation + t * (if (i == 0) 6f else -9f), pivot = Offset.Zero) {
                    val breathe = 1f + 0.04f * sin(phase * 1.3f)
                    scale(s * spec.scale * breathe, pivot = Offset.Zero) {
                        drawPath(paths[i], pal[spec.colorIndex].copy(alpha = spec.alpha / 255f))
                    }
                }
            }
        }
        drawRect(
            Brush.radialGradient(listOf(Color.White.copy(alpha = 0.27f), Color.Transparent), Offset(s * 0.2f, s * 0.1f), s * 0.9f),
        )
    }
}
