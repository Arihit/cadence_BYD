package app.cadence.feature.lyrics

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.res.stringResource
import app.cadence.R
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.unit.dp
import app.cadence.core.theme.LocalReduceMotion
import app.cadence.backend.lyrics.LyricCursor
import app.cadence.backend.lyrics.LyricTiming
import app.cadence.backend.model.LyricLine
import app.cadence.backend.model.LyricWord
import app.cadence.backend.model.Lyrics
import app.cadence.backend.model.Voice
import app.cadence.state.settings.LyricsAlign
import app.cadence.state.settings.UserSettings
import kotlinx.coroutines.delay
import kotlin.math.abs

private const val FOLLOW_RESUME_MS = 3_000L

/**
 * Lines dissolve into the header and controls instead of being cut off at a hard edge.
 * Skipped when [enabled] is false (reduceMotion or window unfocused / Home transition) so Android 10
 * GPUs do not allocate and flush a full-height offscreen FBO while the launcher animates out.
 */
private fun Modifier.fadingEdges(enabled: Boolean): Modifier = if (!enabled) {
    this
} else {
    this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawRect(
                Brush.verticalGradient(0f to Color.Transparent, 0.07f to Color.Black, 0.86f to Color.Black, 1f to Color.Transparent),
                blendMode = BlendMode.DstIn,
            )
        }
}

/** Structural cursor state without continuous float progress, preventing per-tick recompositions during gaps. */
private data class LyricSlot(val activeIndex: Int, val isGap: Boolean)

@Composable
fun LyricsView(
    lyrics: Lyrics,
    position: () -> Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    settings: UserSettings,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val windowResumed = app.cadence.core.theme.LocalWindowResumed.current
    val pulseEnabled = settings.lyricsPulse && isPlaying && !LocalReduceMotion.current && windowResumed
    val wave = app.cadence.LocalContainer.current.wave
    val pulseScale = if (pulseEnabled) {
        val cur by wave.levels.collectAsStateWithLifecycle()
        1f + (cur.hit.coerceIn(0f, 1f) * 0.03f)
    } else 1f
    val pulsedModifier = if (pulseEnabled) modifier.graphicsLayer { scaleX = pulseScale; scaleY = pulseScale } else modifier
    when (lyrics) {
        is Lyrics.Synced -> SyncedLyrics(lyrics.lines, position, isPlaying, onSeek, settings, contentColor, pulsedModifier)
        is Lyrics.Plain -> PlainLyrics(lyrics.text, settings, contentColor, modifier)
        Lyrics.None -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                stringResource(R.string.lyrics_none),
                style = MaterialTheme.typography.titleLarge,
                color = contentColor.copy(alpha = 0.6f),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SyncedLyrics(
    lines: List<LyricLine>,
    position: () -> Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    settings: UserSettings,
    contentColor: Color,
    modifier: Modifier,
) {
    // Playback clock pauses immediately on window focus loss (Home) as well as lifecycle pause.
    val clock = remember { mutableLongStateOf(position()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val windowResumed = app.cadence.core.theme.LocalWindowResumed.current
    LaunchedEffect(isPlaying, settings.karaoke, lifecycle, windowResumed) {
        clock.longValue = position()
        if (!isPlaying || !windowResumed) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (settings.karaoke) {
                while (true) withFrameMillis { clock.longValue = position() }
            } else {
                while (true) {
                    clock.longValue = position()
                    delay(100)
                }
            }
        }
    }
    // Only changes on line transitions or entering/leaving an instrumental gap — never on gap progress ticks.
    val slot by remember(lines) {
        derivedStateOf {
            when (val c = LyricTiming.cursor(lines, clock.longValue)) {
                is LyricCursor.Line -> LyricSlot(c.index, isGap = false)
                is LyricCursor.Gap -> LyricSlot(c.nextIndex, isGap = true)
            }
        }
    }
    val activeIndex = slot.activeIndex

    val listState = rememberLazyListState()
    var userScrollAt by remember { mutableLongStateOf(0L) }
    var following by remember { mutableStateOf(true) }
    val userScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) { userScrollAt = SystemClock.uptimeMillis(); following = false }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(userScrollAt) {
        if (userScrollAt == 0L) return@LaunchedEffect
        delay(FOLLOW_RESUME_MS)
        following = true
    }

    val reduceMotion = LocalReduceMotion.current
    LaunchedEffect(activeIndex, following, windowResumed) {
        if (!following || !windowResumed) return@LaunchedEffect
        val target = activeIndex.coerceAtLeast(0)
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
        if (item != null && !reduceMotion) {
            listState.animateScrollBy(item.offset.toFloat(), spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessVeryLow * 1.6f))
        } else {
            listState.scrollToItem(target)
        }
    }

    val useFadingEdges = !reduceMotion && windowResumed
    BoxWithConstraints(modifier.fillMaxSize()) {
        val anchor = maxHeight * settings.lyricsAnchor
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().nestedScroll(userScroll).fadingEdges(useFadingEdges),
            contentPadding = PaddingValues(top = anchor, bottom = maxHeight * 0.6f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(lines, key = { i, l -> "$i-${l.startMs}" }) { i, line ->
                Column {
                    AnimatedVisibility(
                        visible = slot.isGap && activeIndex == i,
                        enter = fadeIn() + expandVertically() + scaleIn(initialScale = 0.6f),
                        exit = fadeOut() + shrinkVertically() + scaleOut(targetScale = 0.6f),
                    ) {
                        GapDots(
                            progress = { (LyricTiming.cursor(lines, clock.longValue) as? LyricCursor.Gap)?.progress ?: 1f },
                            color = contentColor,
                            alignEnd = line.voice == Voice.Secondary,
                        )
                    }
                    LyricLineItem(
                        line = line,
                        distance = i - activeIndex,
                        isActive = !slot.isGap && i == activeIndex,
                        clock = clock,
                        browsing = !following,
                        settings = settings,
                        color = contentColor,
                        onClick = {
                            onSeek(line.startMs)
                            clock.longValue = line.startMs
                            following = true
                        },
                    )
                }
            }
            // Waiting dots after the final line during a long outro (nextIndex points past the last line).
            item(key = "outro") {
                AnimatedVisibility(
                    visible = slot.isGap && activeIndex >= lines.size,
                    enter = fadeIn() + expandVertically() + scaleIn(initialScale = 0.6f),
                    exit = fadeOut() + shrinkVertically() + scaleOut(targetScale = 0.6f),
                ) {
                    GapDots(
                        progress = { (LyricTiming.cursor(lines, clock.longValue) as? LyricCursor.Gap)?.progress ?: 1f },
                        color = contentColor,
                        alignEnd = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun LyricLineItem(
    line: LyricLine,
    distance: Int,
    isActive: Boolean,
    clock: MutableLongState,
    browsing: Boolean,
    settings: UserSettings,
    color: Color,
    onClick: () -> Unit,
) {
    val reduceMotion = LocalReduceMotion.current
    val targetAlpha = when { isActive -> 1f; browsing -> 0.7f; else -> 0.32f }
    val alpha = if (reduceMotion) {
        targetAlpha
    } else {
        animateFloatAsState(targetAlpha, tween(400), label = "alpha").value
    }
    val scale = if (reduceMotion) {
        1f
    } else {
        animateFloatAsState(if (isActive) 1f else 0.94f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow), label = "scale").value
    }
    val blurDp = if (!settings.lyricsBlur || reduceMotion) {
        0f
    } else {
        animateFloatAsState(
            if (isActive || browsing) 0f else (abs(distance).coerceAtMost(4) * 1.1f),
            tween(500), label = "blur",
        ).value
    }

    val end = settings.lyricsAlign == LyricsAlign.Start && line.voice == Voice.Secondary
    val center = settings.lyricsAlign == LyricsAlign.Center
    val align = when { center -> TextAlign.Center; end -> TextAlign.End; else -> TextAlign.Start }
    val origin = when { center -> TransformOrigin(0.5f, 0.5f); end -> TransformOrigin(1f, 0.5f); else -> TransformOrigin(0f, 0.5f) }
    val base = MaterialTheme.typography.headlineMedium
    val style = base.copy(
        fontSize = base.fontSize * settings.lyricsScale,
        lineHeight = base.lineHeight * settings.lyricsScale,
        fontWeight = FontWeight(settings.lyricsWeight.coerceIn(100, 900)),
        textAlign = align,
        lineBreak = LineBreak.Heading,
    )

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(remember { MutableInteractionSource() }, indication = androidx.compose.material3.ripple(), onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 10.dp)
            .let { m -> if (scale != 1f) m.graphicsLayer { scaleX = scale; scaleY = scale; transformOrigin = origin } else m }
            .let { m -> if (blurDp > 0.05f) m.blur(blurDp.dp) else m },
        horizontalAlignment = when { center -> Alignment.CenterHorizontally; end -> Alignment.End; else -> Alignment.Start },
    ) {
        val karaoke = settings.karaoke && isActive && line.words.isNotEmpty()
        KaraokeText(line.text, line.words, style, color, alpha, karaoke, clock)
        val translation = line.translation
        if (settings.lyricsTranslation && !translation.isNullOrBlank()) {
            val trBase = MaterialTheme.typography.titleMedium
            val trStyle = trBase.copy(
                fontSize = trBase.fontSize * settings.lyricsScale,
                lineHeight = trBase.lineHeight * settings.lyricsScale * 1.15f,
                fontWeight = FontWeight.Medium,
                textAlign = align,
                lineBreak = LineBreak.Heading,
            )
            Text(
                text = translation,
                style = trStyle,
                color = color.copy(alpha = (alpha * 0.78f).coerceIn(0.22f, 0.88f)),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (line.background.isNotEmpty()) {
            val bgStyle = MaterialTheme.typography.titleLarge.copy(
                fontSize = MaterialTheme.typography.titleLarge.fontSize * settings.lyricsScale,
                fontWeight = FontWeight.SemiBold, textAlign = align, lineBreak = LineBreak.Heading,
            )
            KaraokeText(
                line.background.joinToString(" ") { it.text }, line.background, bgStyle, color,
                alpha * 0.8f, settings.karaoke && isActive, clock,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/**
 * Draws the line dim, then repaints each sung word bright, clipped left-to-right by its progress.
 * Reads the clock only in the draw phase, so a playing line costs a redraw per frame, not a recomposition.
 */
@Composable
private fun KaraokeText(
    text: String,
    words: List<LyricWord>,
    style: TextStyle,
    color: Color,
    alpha: Float,
    karaoke: Boolean,
    clock: MutableLongState,
    modifier: Modifier = Modifier,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val ranges = remember(text, words) { wordRanges(text, words) }
    val feather = with(LocalDensity.current) { 14.dp.toPx() }
    Text(
        text = text,
        style = style,
        color = if (karaoke) color.copy(alpha = 0.32f) else color.copy(alpha = alpha),
        onTextLayout = { layout = it },
        modifier = modifier.drawWithContent {
            drawContent()
            val l = layout ?: return@drawWithContent
            if (!karaoke) return@drawWithContent
            val pos = clock.longValue
            // Batch completed words on the same visual line into one drawText call instead of
            // redrawing the entire text layout once per sung word every frame.
            var runLeft = Float.NaN
            var runTop = Float.NaN
            var runRight = Float.NaN
            var runBottom = Float.NaN
            fun flushCompletedRun() {
                if (!runLeft.isNaN()) {
                    clipRect(runLeft - 2f, runTop, runRight + 2f, runBottom) {
                        drawText(l, color = color)
                    }
                    runLeft = Float.NaN
                }
            }
            for ((w, range) in words.zip(ranges)) {
                val p = LyricTiming.wordProgress(w, pos)
                if (p <= 0f) break
                val box = wordBox(l, range) ?: continue
                if (p >= 1f) {
                    if (runLeft.isNaN()) {
                        runLeft = box.left; runTop = box.top; runRight = box.right; runBottom = box.bottom
                    } else if (abs(box.top - runTop) < 1f) {
                        runLeft = minOf(runLeft, box.left)
                        runRight = maxOf(runRight, box.right)
                        runBottom = maxOf(runBottom, box.bottom)
                    } else {
                        flushCompletedRun()
                        runLeft = box.left; runTop = box.top; runRight = box.right; runBottom = box.bottom
                    }
                } else {
                    flushCompletedRun()
                    val edge = box.left + box.width * p
                    clipRect(box.left - 2f, box.top, edge + feather * 0.5f, box.bottom) {
                        drawText(
                            l,
                            brush = Brush.horizontalGradient(
                                0f to color, 1f to color.copy(alpha = 0.32f),
                                startX = edge - feather * 0.5f, endX = edge + feather * 0.5f,
                            ),
                        )
                    }
                }
            }
            flushCompletedRun()
        },
    )
}

private fun wordRanges(text: String, words: List<LyricWord>): List<IntRange> {
    var from = 0
    return words.map { w ->
        val start = text.indexOf(w.text, from).takeIf { it >= 0 } ?: from
        val end = (start + w.text.length).coerceAtMost(text.length)
        from = end
        start until end
    }
}

private fun wordBox(l: TextLayoutResult, range: IntRange): Rect? {
    if (range.isEmpty() || range.last >= l.layoutInput.text.length) return null
    val first = l.getBoundingBox(range.first)
    val last = l.getBoundingBox(range.last)
    // A word never wraps mid-way; if the boxes disagree on line, fall back to the first glyph's line.
    return if (abs(first.top - last.top) < 1f) Rect(first.left, first.top, last.right, last.bottom) else first
}

/** Three dots that fill one after another across an instrumental break, breathing while they wait. */
@Composable
private fun GapDots(progress: () -> Float, color: Color, alignEnd: Boolean) {
    val animate = !app.cadence.core.theme.LocalReduceMotion.current && app.cadence.core.theme.LocalWindowResumed.current
    val breatheState = if (animate) {
        rememberInfiniteTransition(label = "breathe")
            .animateFloat(0.9f, 1.15f, infiniteRepeatable(tween(1100), RepeatMode.Reverse), label = "b")
    } else null
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 18.dp),
        horizontalArrangement = if (alignEnd) Arrangement.spacedBy(10.dp, Alignment.End) else Arrangement.spacedBy(10.dp),
    ) {
        repeat(3) { i ->
            Box(
                Modifier
                    .size(14.dp)
                    .graphicsLayer {
                        val breathe = breatheState?.value ?: 1f
                        val p = progress()
                        val fill = ((p * 3f) - i).coerceIn(0f, 1f)
                        scaleX = breathe * (0.85f + 0.15f * fill)
                        scaleY = scaleX
                        this.alpha = 0.3f + 0.7f * fill
                        // Shrink away together right before the next line lands.
                        if (p > 0.94f) { val out = 1f - (p - 0.94f) / 0.06f; scaleX *= out; scaleY *= out }
                    }
                    .background(color, CircleShape),
            )
        }
    }
}

@Composable
private fun PlainLyrics(text: String, settings: UserSettings, color: Color, modifier: Modifier) {
    val base = MaterialTheme.typography.headlineSmall
    val useFadingEdges = !LocalReduceMotion.current && app.cadence.core.theme.LocalWindowResumed.current
    Column(modifier.fillMaxSize().fadingEdges(useFadingEdges).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp)) {
        Text(
            stringResource(R.string.lyrics_unsynced),
            style = MaterialTheme.typography.labelLarge,
            color = color.copy(alpha = 0.6f),
            modifier = Modifier.padding(bottom = 16.dp),
        )
        Text(
            text,
            style = base.copy(
                fontSize = base.fontSize * settings.lyricsScale,
                lineHeight = base.lineHeight * settings.lyricsScale * 1.15f,
                fontWeight = FontWeight.Bold,
                textAlign = if (settings.lyricsAlign == LyricsAlign.Center) TextAlign.Center else TextAlign.Start,
                lineBreak = LineBreak.Heading,
            ),
            color = color.copy(alpha = 0.85f),
            modifier = Modifier.fillMaxWidth().padding(bottom = 200.dp),
        )
    }
}
