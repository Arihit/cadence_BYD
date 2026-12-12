package app.cadence.feature.nowplaying

import androidx.compose.animation.core.Animatable
import androidx.compose.ui.res.stringResource
import app.cadence.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cadence.LocalContainer
import app.cadence.core.design.Artwork
import app.cadence.core.design.rememberHaptic
import app.cadence.core.theme.LocalReduceMotion
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private data class MiniPlayerSlice(
    val current: app.cadence.backend.model.TrackInfo?,
    val isPlaying: Boolean,
    val durationMs: Long,
)

/** Floating pill above the navigation bar. Tap or swipe up to expand; swipe sideways to skip. */
@Composable
fun MiniPlayer(onExpand: () -> Unit, dragModifier: Modifier, modifier: Modifier = Modifier) {
    val c = LocalContainer.current
    val slice by remember {
        c.player.state
            .map { MiniPlayerSlice(it.current, it.isPlaying, it.durationMs) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        c.player.state.value.let { MiniPlayerSlice(it.current, it.isPlaying, it.durationMs) },
    )
    val info = slice.current ?: return
    val clock = rememberPlaybackClock(slice.isPlaying, c.player::position)
    val shift = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptic = rememberHaptic()
    val reduce = LocalReduceMotion.current

    Surface(
        onClick = onExpand,
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = if (reduce) 0.dp else 6.dp,
        tonalElevation = if (reduce) 3.dp else 0.dp,
        modifier = modifier
            .fillMaxWidth()
            // With the side navigation rail (landscape) nothing consumes the bottom inset, so the
            // pill would otherwise sit underneath the system navigation bar.
            .navigationBarsPadding()
            .widthIn(max = 640.dp)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .then(dragModifier)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        val v = shift.value
                        if (v < -120f) { c.player.next(); haptic(HapticFeedbackType.GestureEnd) }
                        if (v > 120f) { c.player.previous(); haptic(HapticFeedbackType.GestureEnd) }
                        scope.launch { shift.animateTo(0f) }
                    },
                ) { change, dx -> change.consume(); scope.launch { shift.snapTo(shift.value + dx * 0.6f) } }
            },
    ) {
        Column {
            val rowMod = Modifier.padding(8.dp).let { m ->
                if (shift.value != 0f) m.graphicsLayer { translationX = shift.value; alpha = 1f - (kotlin.math.abs(shift.value) / 600f) } else m
            }
            Row(
                rowMod,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(info.album.id, info.album.colors, Modifier.size(48.dp), RoundedCornerShape(14.dp), coverUrl = info.album.cover)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(info.track.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(info.artist.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                FilledIconButton(
                    onClick = { c.player.togglePlay() },
                    shapes = IconButtonDefaults.shapes(),
                ) { Icon(if (slice.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (slice.isPlaying) stringResource(R.string.cd_pause) else stringResource(R.string.cd_play)) }
                IconButton(onClick = { c.player.next() }) { Icon(Icons.Rounded.SkipNext, stringResource(R.string.cd_next)) }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                LinearProgressIndicator(
                    progress = { (clock.value.toFloat() / slice.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    drawStopIndicator = {},
                )
            }
            Box(Modifier.height(6.dp))
        }
    }
}
