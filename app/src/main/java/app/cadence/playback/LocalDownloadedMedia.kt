package app.cadence.playback

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import app.cadence.backend.engine.CadenceLog
import app.cadence.backend.engine.media.CoverCache
import app.cadence.backend.engine.media.DownloadRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal data class IndexedLocalTrack(
    val uri: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val displayName: String,
    val dateAddedMs: Long,
)

/** Pure matching helpers for local files in `Music/Cadence`, separated for JVM unit tests. */
internal object LocalTrackMatcher {
    private val ws = Regex("\\s+")
    private val leadingTrackNo = Regex("^\\d{1,3}\\s+")
    private val audioExt = Regex("\\.(m4a|mp4|flac|mp3|aac|alac|wav|ogg)$", RegexOption.IGNORE_CASE)

    fun norm(s: String?): String {
        val cleaned = s.orEmpty().trim().lowercase().replace(ws, " ")
        return if (cleaned == "<unknown>" || cleaned == "unknown" || cleaned == "unknown artist" || cleaned == "unknown album") "" else cleaned
    }

    /** Extracts a normalized title candidate from a Cadence download filename like `01 Song.m4a` or `01 Artist - Song.m4a`. */
    fun stemFromFileName(displayName: String): String {
        val noExt = audioExt.replace(displayName.trim(), "")
        return norm(leadingTrackNo.replace(noExt, ""))
    }

    /** Extracts `(artist, album)` from a relative path like `Music/Cadence/<artist>/<album>/`. */
    fun artistAlbumFromRelativePath(relativePath: String?): Pair<String?, String?> {
        val raw = relativePath.orEmpty().replace('\\', '/').trim('/')
        val afterRoot = when {
            raw.equals("Music/Cadence", ignoreCase = true) -> ""
            raw.startsWith("Music/Cadence/", ignoreCase = true) -> raw.substring("Music/Cadence/".length)
            else -> ""
        }
        if (afterRoot.isEmpty()) return null to null
        val parts = afterRoot.split('/').filter { it.isNotBlank() }
        return when {
            parts.size >= 2 -> parts[parts.size - 2] to parts[parts.size - 1]
            else -> null to null
        }
    }

    private fun textMatches(want: String, cand: String): Boolean =
        want == cand || want in cand || cand in want

    fun matches(
        title: String,
        artist: String,
        album: String,
        candidate: IndexedLocalTrack,
    ): Boolean {
        val wantTitle = norm(title)
        if (wantTitle.isEmpty()) return false
        val wantArtist = norm(artist)
        val wantAlbum = norm(album)

        val candTitle = norm(candidate.title)
        val candArtist = norm(candidate.artist)
        val candAlbum = norm(candidate.album)

        // Never cross-match a local file whose known artist or album contradicts the requested track.
        if (wantArtist.isNotEmpty() && candArtist.isNotEmpty() && !textMatches(wantArtist, candArtist)) {
            return false
        }
        if (wantAlbum.isNotEmpty() && candAlbum.isNotEmpty() && !textMatches(wantAlbum, candAlbum)) {
            return false
        }

        val stem = stemFromFileName(candidate.displayName)
        val fileArtist = if (stem.endsWith(" - $wantTitle")) {
            stem.removeSuffix(" - $wantTitle").trim()
        } else {
            ""
        }
        if (wantArtist.isNotEmpty() && fileArtist.isNotEmpty() && !textMatches(wantArtist, fileArtist)) {
            return false
        }

        val titleMatched = (candTitle.isNotEmpty() && candTitle == wantTitle) ||
            stem == wantTitle ||
            (wantArtist.isNotEmpty() && stem == "$wantArtist - $wantTitle") ||
            fileArtist.isNotEmpty()
        if (!titleMatched) return false

        // When the track specifies an artist, require positive artist (or exact album) confirmation so
        // two same-title songs by different singers never collide on a title-only filename.
        if (wantArtist.isNotEmpty()) {
            val artistConfirmed = (candArtist.isNotEmpty() && textMatches(wantArtist, candArtist)) ||
                (fileArtist.isNotEmpty() && textMatches(wantArtist, fileArtist))
            val albumConfirmed = wantAlbum.isNotEmpty() && candAlbum.isNotEmpty() && textMatches(wantAlbum, candAlbum)
            return artistConfirmed || albumConfirmed
        }
        return true
    }

    fun findBest(
        title: String,
        artist: String,
        album: String,
        candidates: List<IndexedLocalTrack>,
    ): IndexedLocalTrack? {
        val wantArtist = norm(artist)
        val wantAlbum = norm(album)
        val matched = candidates.filter { matches(title, artist, album, it) }
        if (matched.isEmpty()) return null
        // Prefer exact artist + exact album match, then exact album match, then the newest file.
        return matched.sortedWith(
            compareByDescending<IndexedLocalTrack> { wantArtist.isNotEmpty() && norm(it.artist) == wantArtist }
                .thenByDescending { wantAlbum.isNotEmpty() && norm(it.album) == wantAlbum }
                .thenByDescending { it.dateAddedMs },
        ).firstOrNull()
    }
}

/**
 * Resolves catalogue tracks to already-downloaded local files (either recorded in [DownloadRegistry]
 * or sitting in the shared `Music/Cadence` directory from a previous/coexisting install).
 */
object LocalDownloadedMedia {
    @Volatile private var indexed: List<IndexedLocalTrack> = emptyList()
    @Volatile private var indexedByTitle: Map<String, List<IndexedLocalTrack>> = emptyMap()
    @Volatile private var indexedByUri: Map<String, IndexedLocalTrack> = emptyMap()
    @Volatile private var lastScanMs: Long = 0L
    private val resolvedCache = ConcurrentHashMap<String, String>()
    private val recordScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    fun refreshAsync(context: Context, scope: CoroutineScope = recordScope) {
        val appCtx = context.applicationContext
        scope.launch(Dispatchers.IO) { refreshNow(appCtx) }
    }

    fun refreshNow(context: Context) {
        val appCtx = context.applicationContext
        val tracks = ArrayList<IndexedLocalTrack>()
        val seenNames = HashSet<String>()

        // 1. MediaStore query covers all files in Music/Cadence across Android 10+ when audio permission is granted.
        runCatching {
            val proj = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.RELATIVE_PATH,
            )
            appCtx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                proj,
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Music/Cadence%"),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val title = c.getString(1)
                    val relPath = c.getString(6)
                    val (pathArtist, pathAlbum) = LocalTrackMatcher.artistAlbumFromRelativePath(relPath)
                    val rawArtist = c.getString(2)
                    val rawAlbum = c.getString(3)
                    val artist = if (LocalTrackMatcher.norm(rawArtist).isNotEmpty()) rawArtist else pathArtist
                    val album = if (LocalTrackMatcher.norm(rawAlbum).isNotEmpty()) rawAlbum else pathAlbum
                    val displayName = c.getString(4).orEmpty()
                    val dateAddedMs = c.getLong(5) * 1000L
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString()
                    tracks += IndexedLocalTrack(uri, title, artist, album, displayName, dateAddedMs)
                    if (displayName.isNotBlank()) {
                        val normRel = relPath.orEmpty().replace('\\', '/').trim('/').lowercase()
                        seenNames += "$normRel/${displayName.lowercase()}"
                    }
                }
            }
        }.onFailure { CadenceLog.e("local", "MediaStore scan failed", it) }

        // 2. Direct filesystem fallback for Android 10 head units where MediaScanner lags behind.
        runCatching {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Cadence")
            if (dir.isDirectory && dir.canRead()) {
                dir.walkTopDown().maxDepth(4).filter { it.isFile && isAudioFile(it.name) }.forEach { f ->
                    val relParent = f.parentFile?.relativeToOrNull(dir)?.path?.replace('\\', '/').orEmpty()
                    val fullRel = if (relParent.isNotEmpty()) "Music/Cadence/$relParent" else "Music/Cadence"
                    val relKey = "${fullRel.lowercase()}/${f.name.lowercase()}"
                    if (relKey in seenNames) return@forEach
                    val (pathArtist, pathAlbum) = LocalTrackMatcher.artistAlbumFromRelativePath(fullRel)
                    tracks += IndexedLocalTrack(
                        uri = Uri.fromFile(f).toString(),
                        title = null,
                        artist = pathArtist,
                        album = pathAlbum,
                        displayName = f.name,
                        dateAddedMs = f.lastModified(),
                    )
                }
            }
        }.onFailure { CadenceLog.e("local", "Filesystem scan failed", it) }

        val byTitle = HashMap<String, MutableList<IndexedLocalTrack>>()
        val byUri = HashMap<String, IndexedLocalTrack>(tracks.size * 2)
        for (t in tracks) {
            byUri[t.uri] = t
            val k1 = LocalTrackMatcher.norm(t.title)
            if (k1.isNotEmpty()) byTitle.getOrPut(k1) { ArrayList() }.add(t)
            val k2 = LocalTrackMatcher.stemFromFileName(t.displayName)
            if (k2.isNotEmpty() && k2 != k1) byTitle.getOrPut(k2) { ArrayList() }.add(t)
            val afterDash = k2.substringAfter(" - ", "").trim()
            if (afterDash.isNotEmpty() && afterDash != k1 && afterDash != k2) {
                byTitle.getOrPut(afterDash) { ArrayList() }.add(t)
            }
        }
        indexed = tracks
        indexedByTitle = byTitle
        indexedByUri = byUri
        lastScanMs = System.currentTimeMillis()
        resolvedCache.clear()
        CadenceLog.i("local", "indexed ${tracks.size} local files in Music/Cadence")
    }

    private fun cacheKey(trackId: String, title: String, artist: String, album: String): String =
        "$trackId|${LocalTrackMatcher.norm(title)}|${LocalTrackMatcher.norm(artist)}|${LocalTrackMatcher.norm(album)}"

    /** Fast in-memory check used by the queue prefetcher (no disk or ContentResolver I/O). */
    fun hasLocal(item: MediaItem): Boolean {
        val trackId = item.mediaId
        if (trackId.isBlank()) return false
        val title = item.mediaMetadata.title?.toString().orEmpty()
        val artist = item.mediaMetadata.artist?.toString().orEmpty()
        val album = item.mediaMetadata.albumTitle?.toString().orEmpty()
        if (resolvedCache.containsKey(cacheKey(trackId, title, artist, album))) return true
        val titleKey = LocalTrackMatcher.norm(title)
        if (titleKey.isEmpty()) return false
        val bucket = indexedByTitle[titleKey] ?: return false
        return LocalTrackMatcher.findBest(title, artist, album, bucket) != null
    }

    /** Returns a playable local [Uri] (content:// or file://) if this track already exists on device, else null. */
    fun resolveUri(
        context: Context,
        trackId: String,
        title: String,
        artist: String,
        album: String,
    ): Uri? {
        if (trackId.isBlank()) return null
        val appCtx = context.applicationContext
        val key = cacheKey(trackId, title, artist, album)

        // Fast path: in-memory hit for tracks already matched this session.
        resolvedCache[key]?.let { cached ->
            if (uriExists(appCtx, cached)) return toPlayableUri(cached)
            resolvedCache.remove(key)
        }

        // 1. Tracks recorded in DownloadRegistry — cross-checked against indexed metadata so a
        // previously mis-attributed same-title record cannot play the wrong singer/album.
        if (trackId in DownloadRegistry.downloaded.value) {
            val regHit = runCatching { DownloadRegistry.existing(appCtx, trackId).firstOrNull()?.uri }.getOrNull()
            if (regHit != null && uriExists(appCtx, regHit)) {
                val indexedMeta = indexedByUri[regHit]
                val verified = indexedMeta == null ||
                    LocalTrackMatcher.matches(title, artist, album, indexedMeta)
                if (verified) {
                    resolvedCache[key] = regHit
                    return toPlayableUri(regHit)
                }
                CadenceLog.i("local", "ignoring mismatched registry hit for $trackId ($artist - $title) -> $regHit (${indexedMeta.artist} - ${indexedMeta.title})")
            }
        }

        // 2. Match against the in-memory Music/Cadence index (e.g. downloaded by original Cadence).
        val titleKey = LocalTrackMatcher.norm(title)
        if (titleKey.isEmpty()) return null
        val bucket = indexedByTitle[titleKey] ?: return null
        val match = LocalTrackMatcher.findBest(title, artist, album, bucket) ?: return null
        if (!uriExists(appCtx, match.uri)) return null

        resolvedCache[key] = match.uri
        return toPlayableUri(match.uri)
    }

    /**
     * If [coverUrl] is not yet in the shared cover disk cache and this track already exists locally,
     * extracts the embedded cover art from the local audio file once and writes it into [CoverCache].
     * Must be called from a background thread (never during list scrolling).
     */
    fun seedCoverFromLocalAudio(
        context: Context,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        coverUrl: String?,
    ): Boolean {
        if (coverUrl.isNullOrBlank()) return false
        val appCtx = context.applicationContext
        if (CoverCache.hasCachedSource(appCtx, coverUrl)) return false
        val localUri = resolveUri(appCtx, trackId, title, artist, album) ?: return false
        val retriever = MediaMetadataRetriever()
        val bytes = try {
            if (localUri.scheme == "file") {
                val path = localUri.path ?: return false
                retriever.setDataSource(path)
            } else {
                retriever.setDataSource(appCtx, localUri)
            }
            retriever.embeddedPicture
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
        val seeded = CoverCache.seedCoverBytes(appCtx, coverUrl, bytes)
        if (seeded) {
            CadenceLog.i("local", "seeded cover cache from local audio for $trackId ($artist - $title)")
        }
        return seeded
    }

    private fun isAudioFile(name: String): Boolean {
        val low = name.lowercase()
        return low.endsWith(".m4a") || low.endsWith(".flac") || low.endsWith(".mp3") || low.endsWith(".aac") || low.endsWith(".mp4")
    }

    private fun toPlayableUri(raw: String): Uri =
        if (raw.startsWith("content:") || raw.startsWith("file:")) Uri.parse(raw) else Uri.fromFile(File(raw))

    private fun uriExists(context: Context, raw: String): Boolean = runCatching {
        when {
            raw.startsWith("content:") -> context.contentResolver.openAssetFileDescriptor(Uri.parse(raw), "r")?.use { true } ?: false
            raw.startsWith("file:") -> File(Uri.parse(raw).path.orEmpty()).let { it.isFile && it.length() > 0L }
            else -> File(raw).let { it.isFile && it.length() > 0L }
        }
    }.getOrDefault(false)
}
