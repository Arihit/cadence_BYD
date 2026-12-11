package app.cadence.playback

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import app.cadence.backend.engine.CadenceLog
import app.cadence.backend.engine.media.DownloadRecord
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

    fun norm(s: String?): String = s.orEmpty().trim().lowercase().replace(ws, " ")

    /** Extracts a normalized title candidate from a Cadence download filename like `01 Song.m4a` or `01 Artist - Song.m4a`. */
    fun stemFromFileName(displayName: String): String {
        val noExt = audioExt.replace(displayName.trim(), "")
        return norm(leadingTrackNo.replace(noExt, ""))
    }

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

        if (candTitle.isNotEmpty() && candTitle == wantTitle) {
            val artistOk = wantArtist.isEmpty() || candArtist.isEmpty() ||
                wantArtist == candArtist || wantArtist in candArtist || candArtist in wantArtist
            val albumOk = wantAlbum.isEmpty() || candAlbum.isEmpty() ||
                wantAlbum == candAlbum || wantAlbum in candAlbum || candAlbum in wantAlbum
            if (artistOk && albumOk) return true
        }

        // Fallback when MediaStore tags are missing or the file came from a direct folder scan.
        val stem = stemFromFileName(candidate.displayName)
        if (stem == wantTitle) return true
        if (wantArtist.isNotEmpty() && stem == "$wantArtist - $wantTitle") return true
        if (stem.endsWith(" - $wantTitle")) {
            val fileArtist = stem.removeSuffix(" - $wantTitle").trim()
            if (wantArtist.isEmpty() || fileArtist == wantArtist || wantArtist in fileArtist || fileArtist in wantArtist) {
                return true
            }
        }
        return false
    }

    fun findBest(
        title: String,
        artist: String,
        album: String,
        candidates: List<IndexedLocalTrack>,
    ): IndexedLocalTrack? {
        val wantAlbum = norm(album)
        val matched = candidates.filter { matches(title, artist, album, it) }
        if (matched.isEmpty()) return null
        // Prefer an exact album match, then the newest file.
        return matched.sortedWith(
            compareByDescending<IndexedLocalTrack> { wantAlbum.isNotEmpty() && norm(it.album) == wantAlbum }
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
                    val artist = c.getString(2)
                    val album = c.getString(3)
                    val displayName = c.getString(4).orEmpty()
                    val dateAddedMs = c.getLong(5) * 1000L
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString()
                    tracks += IndexedLocalTrack(uri, title, artist, album, displayName, dateAddedMs)
                    if (displayName.isNotBlank()) seenNames += displayName.lowercase()
                }
            }
        }.onFailure { CadenceLog.e("local", "MediaStore scan failed", it) }

        // 2. Direct filesystem fallback for Android 10 head units where MediaScanner lags behind.
        runCatching {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Cadence")
            if (dir.isDirectory && dir.canRead()) {
                dir.walkTopDown().maxDepth(4).filter { it.isFile && isAudioFile(it.name) }.forEach { f ->
                    if (f.name.lowercase() in seenNames) return@forEach
                    val parentAlbum = f.parentFile?.takeIf { it != dir }?.name
                    val grandParentArtist = f.parentFile?.parentFile?.takeIf { it != dir }?.name
                    tracks += IndexedLocalTrack(
                        uri = Uri.fromFile(f).toString(),
                        title = null,
                        artist = grandParentArtist,
                        album = parentAlbum,
                        displayName = f.name,
                        dateAddedMs = f.lastModified(),
                    )
                }
            }
        }.onFailure { CadenceLog.e("local", "Filesystem scan failed", it) }

        val byTitle = HashMap<String, MutableList<IndexedLocalTrack>>()
        for (t in tracks) {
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
        lastScanMs = System.currentTimeMillis()
        resolvedCache.clear()
        CadenceLog.i("local", "indexed ${tracks.size} local files in Music/Cadence")
    }

    /** Fast in-memory check used by the queue prefetcher (no disk or ContentResolver I/O). */
    fun hasLocal(item: MediaItem): Boolean {
        val trackId = item.mediaId
        if (trackId.isBlank()) return false
        if (resolvedCache.containsKey(trackId) || trackId in DownloadRegistry.downloaded.value) return true
        val title = item.mediaMetadata.title?.toString().orEmpty()
        val artist = item.mediaMetadata.artist?.toString().orEmpty()
        val album = item.mediaMetadata.albumTitle?.toString().orEmpty()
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

        // Fast path: in-memory hit for tracks already matched this session.
        resolvedCache[trackId]?.let { cached ->
            if (uriExists(appCtx, cached)) return toPlayableUri(cached)
            resolvedCache.remove(trackId)
        }

        // 1. Tracks already known to DownloadRegistry (downloaded by this app or previously discovered).
        if (trackId in DownloadRegistry.downloaded.value) {
            val regHit = runCatching { DownloadRegistry.existing(appCtx, trackId).firstOrNull()?.uri }.getOrNull()
            if (regHit != null && uriExists(appCtx, regHit)) {
                resolvedCache[trackId] = regHit
                return toPlayableUri(regHit)
            }
        }

        // 2. Match against the in-memory Music/Cadence index (e.g. downloaded by original Cadence).
        val titleKey = LocalTrackMatcher.norm(title)
        if (titleKey.isEmpty()) return null
        val bucket = indexedByTitle[titleKey] ?: return null
        val match = LocalTrackMatcher.findBest(title, artist, album, bucket) ?: return null
        if (!uriExists(appCtx, match.uri)) return null

        resolvedCache[trackId] = match.uri
        recordScope.launch {
            runCatching {
                DownloadRegistry.record(
                    appCtx,
                    DownloadRecord(trackId, "", match.uri, match.displayName, match.dateAddedMs),
                )
            }
        }
        return toPlayableUri(match.uri)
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
