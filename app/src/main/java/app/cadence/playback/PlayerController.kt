@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.cadence.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import app.cadence.backend.model.AudioFormatInfo
import app.cadence.backend.model.AudioQuality
import app.cadence.backend.api.RecommendationService
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.cadence.backend.engine.media.CoverCache
import app.cadence.core.design.ArtworkRenderer
import app.cadence.core.design.coverAtSize
import app.cadence.core.design.notifyCoverSeeded
import app.cadence.core.design.prefetchCover
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.cadence.state.JsonStore
import app.cadence.backend.api.MusicRepository
import app.cadence.state.library.UserLibrary
import app.cadence.backend.model.TrackInfo
import app.cadence.state.settings.UserSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

enum class Repeat { Off, All, One }

private const val STATION_BATCH = 9
private const val AUTOPLAY_BATCH = 4

data class PlayerState(
    val connected: Boolean = false,
    /** Queue in natural (insertion) order. */
    val queue: List<TrackInfo> = emptyList(),
    val index: Int = -1,
    /** Indices into [queue] that will play after the current one, honoring shuffle. */
    val upNext: List<Int> = emptyList(),
    val isPlaying: Boolean = false,
    val buffering: Boolean = false,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeat: Repeat = Repeat.Off,
    val contextTitle: String? = null,
    /** Playlist id when the current queue was started from a playlist (for "Go to playlist"). */
    val contextPlaylistId: String? = null,
    val sleepAtMs: Long? = null,
    /** First queue index that autoplay appended (shown under an "Autoplay" divider), or -1. */
    val autoplayFrom: Int = -1,
    /** Encoding of the stream actually selected by the player, merged over library info. */
    val format: AudioFormatInfo? = null,
    /** Live radio track/show title parsed from in-stream ID3/`emsg` metadata, or null. */
    val liveNowPlaying: String? = null,
) {
    val current: TrackInfo? get() = queue.getOrNull(index)
}

/** UI-side handle on the playback service. All calls are no-ops until the controller connects. */
class PlayerController(
    private val context: Context,
    private val repo: MusicRepository,
    private val recommendations: RecommendationService,
    private val library: JsonStore<UserLibrary>,
    private val settings: JsonStore<UserSettings>,
    private val scope: CoroutineScope,
) {
    private var controller: MediaController? = null
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()
    private var sleepJob: Job? = null
    private var restored = false

    init {
        scope.launch {
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val c = MediaController.Builder(context, token).buildAsync().await()
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = sync(events)
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    _state.value = _state.value.copy(liveNowPlaying = null)
                    if (settings.state.value.listeningHistory) mediaItem?.mediaId?.let { id -> library.update { it.played(id) } }
                    topUpAutoplay()
                    persist()
                }
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    val liveTitle = mediaMetadata.title?.toString()?.trim()?.replace("\u0000", "")?.takeIf { it.isNotBlank() }
                    val current = _state.value.current
                    if (liveTitle != null && current != null && liveTitle != current.track.title) {
                        val artist = mediaMetadata.artist?.toString()?.trim()?.replace("\u0000", "").orEmpty()
                        val display = if (artist.isNotBlank()) "$liveTitle — $artist" else liveTitle
                        app.cadence.backend.engine.CadenceLog.i("RadioMeta", "title=$liveTitle artist=$artist")
                        _state.value = _state.value.copy(liveNowPlaying = display)
                    }
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) persist() }
                override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                    if (!stationMode && settings.state.value.shuffleMode != shuffleModeEnabled) {
                        settings.update { it.copy(shuffleMode = shuffleModeEnabled) }
                    }
                }
                override fun onRepeatModeChanged(repeatMode: Int) {
                    val normalized = sanitizeRepeatMode(repeatMode)
                    if (settings.state.value.repeatMode != normalized) {
                        settings.update { it.copy(repeatMode = normalized) }
                    }
                }
            })
            restoreIfIdle(c)
            sync()
        }
    }

    /** Current position, read on demand (the lyrics view polls this every frame). */
    fun position(): Long = controller?.currentPosition ?: 0L

    fun play(
        tracks: List<TrackInfo>,
        startIndex: Int = 0,
        shuffle: Boolean? = null,
        contextTitle: String? = null,
        contextPlaylistId: String? = null,
    ) {
        startQueue(tracks, startIndex, shuffle, contextTitle, contextPlaylistId, isStation = false)
    }

    private fun startQueue(
        tracks: List<TrackInfo>,
        startIndex: Int = 0,
        shuffle: Boolean? = null,
        contextTitle: String? = null,
        contextPlaylistId: String? = null,
        isStation: Boolean = false,
    ) {
        val c = controller ?: return
        val tapped = tracks.getOrNull(startIndex)
        if (shuffle != true && tapped != null && !tapped.track.available) return
        val playable = tracks.filter { it.track.available }
        if (playable.isEmpty()) return
        val wasStation = stationMode
        stationMode = isStation
        stationFeedId = null
        _state.value = _state.value.copy(
            contextTitle = contextTitle,
            contextPlaylistId = contextPlaylistId,
            autoplayFrom = if (isStation && playable.size > 1) 1 else -1,
        )
        val effectiveShuffle = resolveShuffleForQueue(
            explicitShuffle = shuffle,
            currentShuffle = c.shuffleModeEnabled,
            savedShuffle = settings.state.value.shuffleMode,
            isStation = isStation,
            wasStation = wasStation,
        )
        c.shuffleModeEnabled = effectiveShuffle
        val start = if (shuffle == true) playable.indices.random() else playable.indexOfFirst { it.id == tapped?.id }.coerceAtLeast(0)
        c.setMediaItems(playable.map(::item), start, 0)
        c.prepare()
        c.play()
        topUpAutoplay()
    }

    fun togglePlay() = controller?.run {
        if (isPlaying) pause() else {
            if (playbackState == Player.STATE_ENDED) seekTo(0)
            // A queue restored at launch is left unprepared so it costs no data until played.
            if (playbackState == Player.STATE_IDLE) prepare()
            play()
        }
    }

    /** Player gain, 0..1; independent of the device volume. */
    fun setVolume(volume: Float) { controller?.volume = volume.coerceIn(0f, 1f) }
    fun pause() = controller?.pause()
    fun next() = controller?.seekToNext()
    fun previous() = controller?.seekToPrevious()
    fun seekTo(ms: Long) = controller?.seekTo(ms)
    fun skipTo(queueIndex: Int) = controller?.run {
        seekTo(queueIndex, 0)
        if (playbackState == Player.STATE_IDLE) prepare()
        play()
    }

    fun toggleShuffle() = controller?.run { shuffleModeEnabled = !shuffleModeEnabled }
    fun cycleRepeat() = controller?.run {
        repeatMode = when (repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun playNext(track: TrackInfo) = controller?.run {
        if (mediaItemCount == 0) play(listOf(track)) else addMediaItem(currentMediaItemIndex + 1, item(track))
    }

    fun addToQueue(track: TrackInfo) = controller?.run {
        if (mediaItemCount == 0) play(listOf(track)) else addMediaItem(item(track))
    }

    fun moveInQueue(from: Int, to: Int) = controller?.moveMediaItem(from, to)
    fun removeFromQueue(index: Int) = controller?.removeMediaItem(index)
    /** An endless queue seeded from one song: it plays first, then similar music keeps coming. */
    fun startStation(seed: TrackInfo) {
        scope.launch {
            controller ?: return@launch
            // Apple's own station for this song first; the local recommender only when Apple has none (offline, no station).
            val apple = runCatching { repo.stationOfSong(seed) }.getOrNull()
            if (apple != null && startAppleRadio(apple.id, apple.title, seed)) return@launch
            val picks = recommendations.similar(seed, library.state.value.suggestLess, STATION_BATCH)
            startQueue(listOf(seed) + picks, contextTitle = "${seed.track.title} Station", isStation = true)
        }
    }

    /** Apple's station for an artist; falls back to a local station from one of the artist's songs. */
    fun startArtistStation(artistId: String, fallbackSeed: TrackInfo?) {
        scope.launch {
            controller ?: return@launch
            val apple = runCatching { repo.stationOfArtist(artistId) }.getOrNull()
            if (apple != null && startAppleRadio(apple.id, apple.title)) return@launch
            fallbackSeed?.let(::startStation)
        }
    }

    /** Apple's personal station; falls back to the local "My Station" mix. */
    fun startPersonalStation() {
        scope.launch {
            controller ?: return@launch
            val apple = runCatching { repo.personalStation() }.getOrNull()
            if (apple != null && startAppleRadio(apple.id, apple.title)) return@launch
            startMyStation()
        }
    }

    /** The Discovery station: an exploration mix, regenerated fresh each time it is started. */
    fun startDiscoveryStation() {
        scope.launch {
            controller ?: return@launch
            val picks = recommendations.discovery(library.state.value.suggestLess, STATION_BATCH + 1)
            if (picks.isEmpty()) return@launch
            startQueue(picks, contextTitle = "Discovery Station", isStation = true)
        }
    }

    /** The user's personal station: heavy rotation from their favourites, saved songs and recents. */
    fun startMyStation() {
        scope.launch {
            controller ?: return@launch
            val lib = library.state.value
            val seedIds = lib.favorites + lib.savedTracks + lib.recentTracks
            val picks = recommendations.heavyRotation(seedIds, lib.suggestLess, STATION_BATCH + 1)
            if (picks.isEmpty()) return@launch
            startQueue(picks, contextTitle = "My Station", isStation = true)
        }
    }

    /** Starts an Apple Music radio station (`st:...`) directly as an endless station queue. */
    fun startAppleStation(playlist: app.cadence.backend.model.Playlist) {
        scope.launch {
            controller ?: return@launch
            val picks = repo.preparePlaylist(playlist.id, forceRefresh = true)
            if (picks.isEmpty()) return@launch
            startQueue(picks, contextTitle = playlist.title, isStation = true)
        }
    }

    // A station keeps itself full even when the global autoplay toggle is off; normal [play] clears it.
    @Volatile private var stationMode = false

    /** Set while an Apple radio station plays: the queue refills from its feed instead of the local recommender. */
    @Volatile private var stationFeedId: String? = null

    /**
     * Plays one of Apple's stations (`st:ra.<id>`): the first batch, then the queue keeps refilling from the same feed.
     * Songs marked "suggest less" are skipped. Returns false when Apple gave nothing (offline, live station), so the caller
     * can fall back.
     */
    suspend fun startAppleRadio(stationId: String, title: String, firstSong: TrackInfo? = null): Boolean {
        controller ?: return false
        val avoid = library.state.value.suggestLess
        val first = (listOfNotNull(firstSong) + repo.stationFeed(stationId) + repo.stationFeed(stationId)).filter { it.id !in avoid || it === firstSong }.distinctBy { it.id }
        if (first.isEmpty()) return false
        startQueue(first, contextTitle = title, isStation = true)
        stationFeedId = stationId
        return true
    }

    private var toppingUp = false

    /**
     * Keeps music going: when autoplay is on and fewer than two songs are left, append songs similar to
     * the current one (never ones already queued or marked "suggest less").
     */
    private fun topUpAutoplay() {
        val c = controller ?: return
        if (toppingUp || !(settings.state.value.autoplay || stationMode) || c.repeatMode != Player.REPEAT_MODE_OFF || c.mediaItemCount == 0) return
        val remaining = c.mediaItemCount - 1 - c.currentMediaItemIndex
        if (remaining >= 2) return
        val current = repo.track(c.currentMediaItem?.mediaId ?: return) ?: return
        val queued = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }.toSet()
        toppingUp = true
        scope.launch {
            try {
                val avoid = queued + library.state.value.suggestLess
                val feedId = stationFeedId
                // Apple's feed first (it knows the station); the local recommender only if Apple answers with nothing new.
                val fromApple = if (feedId == null) emptyList() else repo.stationFeed(feedId).filter { it.id !in avoid }.distinctBy { it.id }
                val picks = fromApple.ifEmpty { recommendations.similar(current, avoid, AUTOPLAY_BATCH) }
                if (picks.isEmpty()) return@launch
                if (_state.value.autoplayFrom < 0) _state.value = _state.value.copy(autoplayFrom = c.mediaItemCount)
                c.addMediaItems(picks.map(::item))
            } finally {
                toppingUp = false
            }
        }
    }

    fun setAutoplay(on: Boolean) {
        settings.update { it.copy(autoplay = on) }
        // Either way, drop the songs the previous autoplay added but that haven't played yet. When
        // turning on, this then regenerates a fresh continuation from the current track rather than
        // keeping whatever stale picks were already appended.
        controller?.run {
            val from = _state.value.autoplayFrom
            if (from in 0 until mediaItemCount) {
                val start = maxOf(from, currentMediaItemIndex + 1)
                if (start < mediaItemCount) removeMediaItems(start, mediaItemCount)
            }
            _state.value = _state.value.copy(autoplayFrom = -1)
        }
        if (on) scope.launch { topUpAutoplay() }
    }

    fun clearUpNext() = controller?.run {
        val cur = currentMediaItemIndex
        if (cur + 1 < mediaItemCount) removeMediaItems(cur + 1, mediaItemCount)
    }

    /** Pause after [minutes]; null cancels. 0 means "end of current song". */
    fun sleepIn(minutes: Int?) {
        sleepJob?.cancel()
        if (minutes == null) { _state.value = _state.value.copy(sleepAtMs = null); return }
        val c = controller ?: return
        val wait = if (minutes == 0) (c.duration - c.currentPosition).coerceAtLeast(0) else minutes * 60_000L
        _state.value = _state.value.copy(sleepAtMs = System.currentTimeMillis() + wait)
        sleepJob = scope.launch {
            delay(wait)
            controller?.pause()
            _state.value = _state.value.copy(sleepAtMs = null)
        }
    }

    private fun item(t: TrackInfo): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(t.track.title)
            .setArtist(t.artist.name)
            .setAlbumTitle(t.album.title)
            // Lets the session's artwork loader draw the procedural art if the cover cannot load.
            .setExtras(CoverBitmapLoader.extras(t.album.id, t.album.colors))
        val cover = t.album.cover
        if (cover != null) {
            // The real album cover for the notification and lock screen. CoverBitmapLoader serves
            // it from the app's cover cache (offline once seen) and falls back to procedural art.
            meta.setArtworkUri(Uri.parse(coverAtSize(cover, "512x512") ?: cover))
        } else {
            // No catalogue cover: fall back to procedural art so the notification is never blank.
            val art = ByteArrayOutputStream().also {
                ArtworkRenderer.bitmap(t.album.id, t.album.colors).compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it)
            }.toByteArray()
            meta.setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        val audioUri = repo.audioUri(t)
        val builder = MediaItem.Builder()
            .setMediaId(t.id)
            .setUri(Uri.parse(audioUri))
            .setMediaMetadata(meta.build())
        if (audioUri.startsWith(app.cadence.backend.engine.stream.WebPlayback.SCHEME) &&
            !app.cadence.backend.engine.stream.WebPlayback.isLibraryTrackId(t.id)
        ) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri("https://cadence.local/widevine/${t.id}")
                    .build(),
            )
        }
        return builder.build()
    }

    private fun sync(events: Player.Events? = null) {
        val c = controller ?: return
        val prev = _state.value
        val structureChanged = events == null ||
            prev.queue.size != c.mediaItemCount ||
            events.containsAny(
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED,
            )
        val queue = if (structureChanged) {
            (0 until c.mediaItemCount).mapNotNull { repo.track(c.getMediaItemAt(it).mediaId) }
        } else {
            prev.queue
        }
        val upNext = if (structureChanged) {
            buildList {
                val tl = c.currentTimeline
                if (!tl.isEmpty) {
                    var i = tl.getNextWindowIndex(c.currentMediaItemIndex, Player.REPEAT_MODE_OFF, c.shuffleModeEnabled)
                    while (i != C.INDEX_UNSET && size < queue.size) { add(i); i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, c.shuffleModeEnabled) }
                }
            }
        } else {
            prev.upNext
        }
        val current = queue.getOrNull(c.currentMediaItemIndex)
        val live = liveFormat(c.currentTracks)
        val tid = current?.id
        val resolvedHint = if (live != null || (tid != null && (app.cadence.backend.engine.stream.StreamPlayback.isSpatial(tid) || app.cadence.backend.engine.stream.StreamPlayback.declaredQuality(tid) != null))) {
            current?.track?.format
        } else {
            null
        }
        _state.value = prev.copy(
            format = withDeclaredDepth(mergeFormat(live, resolvedHint), tid),
            connected = true,
            queue = queue,
            index = if (queue.isEmpty()) -1 else c.currentMediaItemIndex,
            upNext = upNext,
            isPlaying = c.isPlaying,
            buffering = c.playbackState == Player.STATE_BUFFERING,
            durationMs = c.duration.takeIf { it != C.TIME_UNSET } ?: (queue.getOrNull(c.currentMediaItemIndex)?.track?.durationMs ?: 0),
            shuffle = c.shuffleModeEnabled,
            repeat = when (c.repeatMode) { Player.REPEAT_MODE_ONE -> Repeat.One; Player.REPEAT_MODE_ALL -> Repeat.All; else -> Repeat.Off },
        )
        if (structureChanged) prefetchUpcomingCovers(current, queue, upNext)
    }

    /**
     * Warm the current and next couple of upcoming tracks' covers (seeding from any already-downloaded
     * local audio file first so offline/uploaded tracks show immediately without hitting slow cloud
     * blobstore endpoints, then warming the display bucket and neon palette). Guarded by normalized
     * cover IDs so signed URL refreshes or per-frame syncs don't relaunch it.
     */
    private var prefetchedCovers: Set<String> = emptySet()
    private fun prefetchUpcomingCovers(current: TrackInfo?, queue: List<TrackInfo>, upNext: List<Int>) {
        val tracks = buildList {
            if (current != null) add(current)
            upNext.take(2).mapNotNullTo(this) { queue.getOrNull(it) }
        }
        val unique = linkedMapOf<String, TrackInfo>()
        for (t in tracks) {
            val url = t.album.cover ?: continue
            unique.putIfAbsent(CoverCache.coverId(url), t)
        }
        val ids = unique.keys.toSet()
        if (ids.isEmpty() || ids == prefetchedCovers) return
        prefetchedCovers = ids
        scope.launch {
            unique.values.forEach { t ->
                val url = t.album.cover ?: return@forEach
                runCatching {
                    val seeded = withContext(Dispatchers.IO) {
                        LocalDownloadedMedia.seedCoverFromLocalAudio(
                            context = context,
                            trackId = t.id,
                            title = t.track.title,
                            artist = t.artist.name,
                            album = t.album.title,
                            coverUrl = url,
                        )
                    }
                    if (seeded) notifyCoverSeeded()
                    prefetchCover(context, url)
                }
            }
        }
    }

    /** Reads the selected audio track's Format. Lossless decoders report bit depth via pcmEncoding. */
    private fun liveFormat(tracks: Tracks): AudioFormatInfo? {
        val group = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected } ?: return null
        val f = (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let(group::getTrackFormat) ?: return null
        val bits = when (f.pcmEncoding) {
            C.ENCODING_PCM_8BIT -> 8
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
            else -> alacBitDepth(f)
        }
        return AudioFormatInfo(
            codec = AudioQuality.codecForMime(f.sampleMimeType, f.containerMimeType),
            bitDepth = bits,
            sampleRate = f.sampleRate.takeIf { it != Format.NO_VALUE },
            channels = f.channelCount.takeIf { it != Format.NO_VALUE },
            bitrate = listOf(f.averageBitrate, f.bitrate, f.peakBitrate).firstOrNull { it != Format.NO_VALUE },
        )
    }

    /**
     * Lossless streams report the bit depth Apple declares for the content. A CD master arrives as
     * 24-bit ALAC whose low 8 bits are all zero: that is 16-bit audio, and saying 24 would claim a
     * resolution that is not there.
     */
    private fun withDeclaredDepth(f: AudioFormatInfo?, trackId: String?): AudioFormatInfo? {
        if (f == null || trackId == null) return f
        var out = f
        if (f.codec.equals("ALAC", true)) {
            val bits = app.cadence.backend.engine.stream.StreamPlayback.declaredQuality(trackId)?.first
            if (bits != null && bits > 0) out = out.copy(bitDepth = bits)
        }
        if (settings.state.value.streamAtmos != "off" &&
            app.cadence.backend.engine.stream.StreamPlayback.isSpatial(trackId)
        ) {
            out = out.copy(isSpatial = true)
        }
        return out
    }

    /** Stream values win; library info fills whatever the stream didn't report. */
    private fun mergeFormat(live: AudioFormatInfo?, hint: AudioFormatInfo?): AudioFormatInfo? = when {
        live == null -> hint
        hint == null || !live.codec.equals(hint.codec, true) -> live
        else -> live.copy(
            bitDepth = live.bitDepth ?: hint.bitDepth,
            sampleRate = live.sampleRate ?: hint.sampleRate,
            channels = live.channels ?: hint.channels,
            bitrate = live.bitrate ?: hint.bitrate,
        )
    }

    private fun persist() {
        val c = controller ?: return
        val ids = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }
        val idx = c.currentMediaItemIndex
        val pos = c.currentPosition
        val st = _state.value
        library.update {
            it.copy(
                lastQueue = ids,
                lastIndex = idx,
                lastPositionMs = pos,
                lastContextTitle = st.contextTitle,
                lastContextPlaylistId = st.contextPlaylistId,
            )
        }
    }

    private fun restoreIfIdle(c: MediaController) {
        if (restored || c.mediaItemCount > 0) return
        restored = true
        val savedSettings = settings.state.value
        c.shuffleModeEnabled = savedSettings.shuffleMode
        c.repeatMode = sanitizeRepeatMode(savedSettings.repeatMode)
        if (!savedSettings.resumeOnLaunch) return
        val lib = library.state.value
        val tracks = lib.lastQueue.mapNotNull(repo::track)
        if (tracks.isEmpty()) return
        _state.value = _state.value.copy(
            contextTitle = lib.lastContextTitle,
            contextPlaylistId = lib.lastContextPlaylistId,
        )
        // Not prepared here: preparing a streamed track starts downloading it, and reopening the
        // app should not spend mobile data. Playback prepares it (see [togglePlay]).
        c.setMediaItems(tracks.map(::item), lib.lastIndex.coerceIn(0, tracks.lastIndex), lib.lastPositionMs)
    }
}

internal fun sanitizeRepeatMode(mode: Int): Int = when (mode) {
    Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ONE
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ALL
    else -> Player.REPEAT_MODE_OFF
}

internal fun resolveShuffleForQueue(
    explicitShuffle: Boolean?,
    currentShuffle: Boolean,
    savedShuffle: Boolean,
    isStation: Boolean,
    wasStation: Boolean,
): Boolean = when {
    isStation -> false
    explicitShuffle != null -> explicitShuffle
    wasStation -> savedShuffle
    else -> currentShuffle
}

/**
 * ALAC's real bit depth. Media3 leaves pcmEncoding unset for it, but passes the stream's ALAC
 * "magic cookie" (ALACSpecificConfig) as initializationData[0]: byte 5 is the bit depth.
 */
internal fun alacBitDepth(f: Format): Int? =
    f.takeIf { it.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_ALAC }
        ?.initializationData?.firstOrNull()
        ?.takeIf { it.size >= 24 }
        ?.let { it[5].toInt() and 0xFF }
        ?.takeIf { it in setOf(16, 20, 24, 32) }
