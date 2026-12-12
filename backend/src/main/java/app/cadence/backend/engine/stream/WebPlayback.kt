package app.cadence.backend.engine.stream

import android.content.Context
import app.cadence.backend.engine.AmpConfig
import app.cadence.backend.engine.CadenceLog
import app.cadence.backend.real.SessionStore
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * Web Playback + Widevine resolver for AAC-only tracks that lack `enhancedHls` in the catalogue.
 * Mirrors Apple's web player (`webPlayback` -> `28:ctrp256` HLS -> `acquireWebPlaybackLicense`),
 * letting ExoPlayer's native MediaDrm handle Widevine decryption.
 */
object WebPlayback {
    const val SCHEME = "cadence-web"
    private const val PREFIX = "$SCHEME://track/"
    private const val WEB_PLAYBACK_URL = "https://play.music.apple.com/WebObjects/MZPlay.woa/wa/webPlayback"
    private const val LICENSE_URL = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense"
    private const val FLAVOR_AAC_256 = "28:ctrp256"
    private const val MAX_KEY_CACHE = 64
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36"

    val WEB_HEADERS: Map<String, String> = mapOf(
        "Origin" to "https://music.apple.com",
        "Referer" to "https://music.apple.com/",
        "User-Agent" to BROWSER_UA,
    )

    private data class KeyMeta(val keyUri: String, val licenseUrl: String)

    internal data class SelectedAsset(
        val url: String,
        val flavor: String,
        val licenseUrl: String,
        val isHls: Boolean,
    )

    sealed class ResolvedStream {
        data class Hls(val playlistBytes: ByteArray, val encrypted: Boolean) : ResolvedStream()
        data class Direct(val url: String) : ResolvedStream()
    }

    private val keyMetaByTrack = object : LinkedHashMap<String, KeyMeta>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KeyMeta>): Boolean =
            size > MAX_KEY_CACHE
    }

    private val preloadedPlaylists = object : LinkedHashMap<String, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            size > 16
    }

    fun uriFor(trackId: String): String = PREFIX + trackId

    fun trackIdOf(uri: String): String? =
        uri.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf { it.isNotBlank() }

    /** Non-numeric ids (e.g. `i.xxxx`, `a.xxxx`) belong to iCloud Music Library rather than the catalogue. */
    fun isLibraryTrackId(trackId: String): Boolean =
        trackId.isNotBlank() && !trackId.all(Char::isDigit)

    private val subscriptionLibraryIdRegex = Regex("""^a\.(\d+)$""")

    internal fun playbackRequestBody(trackId: String): String =
        JSONObject().apply {
            val subMatch = subscriptionLibraryIdRegex.matchEntire(trackId)
            when {
                subMatch != null -> {
                    put("subscriptionAdamId", subMatch.groupValues[1].toLong())
                    put("isLibrary", true)
                }
                isLibraryTrackId(trackId) -> {
                    put("universalLibraryId", trackId)
                    put("isLibrary", true)
                }
                else -> put("salableAdamId", trackId)
            }
        }.toString()

    internal fun licenseRequestBody(
        trackId: String,
        keyUri: String,
        challengeB64: String,
    ): String = JSONObject()
        .put("challenge", challengeB64)
        .put("key-system", "com.widevine.alpha")
        .put("uri", keyUri)
        .put("adamId", trackId)
        .put("isLibrary", isLibraryTrackId(trackId))
        .put("user-initiated", true)
        .toString()

    internal fun selectAsset(
        song: JSONObject,
        isLibrary: Boolean = false,
        defaultLicenseUrl: String = LICENSE_URL,
    ): SelectedAsset? {
        val songLicense = song.optString("hls-key-server-url").takeIf { it.isNotBlank() } ?: defaultLicenseUrl
        val assets = song.optJSONArray("assets")
        var best: SelectedAsset? = null
        var bestRank = -1
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val url = a.optString("URL").ifBlank { a.optString("url") }.takeIf { it.isNotBlank() } ?: continue
                val flavor = a.optString("flavor")
                val path = runCatching { URL(url).path.lowercase() }.getOrDefault(url.lowercase())
                val isFairPlayM4p = path.endsWith(".m4p")
                val isHls = path.endsWith(".m3u8") ||
                    flavor.contains("ctrp", ignoreCase = true) ||
                    flavor.contains("hls", ignoreCase = true)
                val isDirectClearAudio = !isHls && !isFairPlayM4p &&
                    (path.endsWith(".m4a") || path.endsWith(".mp3") || path.endsWith(".aac") ||
                        path.endsWith(".mp4") || path.endsWith(".flac") || path.endsWith(".wav"))
                val hasAssetLicense = a.optString("license-url").isNotBlank()
                val rank = if (isLibrary) {
                    when {
                        isDirectClearAudio && !hasAssetLicense -> 5
                        flavor == FLAVOR_AAC_256 -> 4
                        isHls && flavor.contains("256") -> 3
                        isHls -> 2
                        !isFairPlayM4p -> 1
                        else -> 0
                    }
                } else {
                    when {
                        flavor == FLAVOR_AAC_256 -> 4
                        isHls && flavor.contains("256") -> 3
                        isHls -> 2
                        !isFairPlayM4p -> 1
                        else -> 0
                    }
                }
                if (rank > bestRank) {
                    val lic = a.optString("license-url").takeIf { it.isNotBlank() } ?: songLicense
                    best = SelectedAsset(url = url, flavor = flavor, licenseUrl = lic, isHls = isHls)
                    bestRank = rank
                    if ((!isLibrary && rank == 4) || (isLibrary && rank == 5)) break
                }
            }
        }
        if (best != null) return best
        val topHls = song.optString("hls-playlist-url").takeIf { it.isNotBlank() }
        if (topHls != null) return SelectedAsset(url = topHls, flavor = "hls-playlist-url", licenseUrl = songLicense, isHls = true)
        val topUrl = song.optString("URL").ifBlank { song.optString("url") }.takeIf { it.isNotBlank() }
        if (topUrl != null) {
            val path = runCatching { URL(topUrl).path.lowercase() }.getOrDefault(topUrl.lowercase())
            return SelectedAsset(url = topUrl, flavor = "direct", licenseUrl = songLicense, isHls = path.endsWith(".m3u8"))
        }
        return null
    }

    /**
     * Resolves [trackId] via Apple's `webPlayback` endpoint into either an HLS media playlist
     * (Widevine or clear) or a direct unencrypted progressive audio URL (common for iCloud uploads).
     */
    fun resolveStream(context: Context, trackId: String): ResolvedStream {
        val (devToken, userToken) = tokens(context)
        val isLibrary = isLibraryTrackId(trackId)
        val body = playbackRequestBody(trackId)
        val resp = postJson(WEB_PLAYBACK_URL, devToken, userToken, body)
        val songList = resp.optJSONArray("songList")
        if (songList == null || songList.length() == 0) {
            val failure = resp.optString("failureType").ifBlank { resp.optString("customerMessage") }
            CadenceLog.e("webplay", "track=$trackId library=$isLibrary empty songList failure='$failure' resp=${resp.toString().take(240)}")
            throw IOException("webPlayback returned no songList for $trackId${if (failure.isNotBlank()) " ($failure)" else ""}")
        }
        val song = songList.getJSONObject(0)
        val selected = selectAsset(song, isLibrary = isLibrary)
            ?: throw IOException("No playable asset for $trackId")
        CadenceLog.i("webplay", "track=$trackId library=$isLibrary hls=${selected.isHls} flavor=${selected.flavor} url=${selected.url}")

        if (!selected.isHls) {
            val path = runCatching { URL(selected.url).path.lowercase() }.getOrDefault(selected.url.lowercase())
            if (path.endsWith(".m4a") || path.endsWith(".mp3") || path.endsWith(".aac") ||
                path.endsWith(".mp4") || path.endsWith(".flac") || path.endsWith(".wav")
            ) {
                return ResolvedStream.Direct(selected.url)
            }
            // Ambiguous extension: probe Content-Type / first bytes before deciding HLS vs progressive.
            val probe = probeUrl(selected.url)
            if (!probe.isHls) {
                return ResolvedStream.Direct(selected.url)
            }
        }

        val rawM3u8 = getText(selected.url)
        if (!rawM3u8.trimStart().startsWith("#EXTM3U")) {
            CadenceLog.i("webplay", "track=$trackId asset did not start with #EXTM3U; treating as direct progressive stream")
            return ResolvedStream.Direct(selected.url)
        }
        val keyUri = extractWidevineKeyUri(rawM3u8)
        if (keyUri != null) {
            synchronized(keyMetaByTrack) { keyMetaByTrack[trackId] = KeyMeta(keyUri, selected.licenseUrl) }
        }
        val resolved = absolutizePlaylist(rawM3u8, URL(selected.url))
        val bytes = resolved.toByteArray(Charsets.UTF_8)
        synchronized(preloadedPlaylists) { preloadedPlaylists[trackId] = bytes }
        CadenceLog.i("webplay", "track=$trackId playlist=${bytes.size}B key=${keyUri != null}")
        return ResolvedStream.Hls(playlistBytes = bytes, encrypted = keyUri != null)
    }

    /** Resolves the HLS media playlist for [trackId] and returns its UTF-8 bytes. */
    fun resolvePlaylistBytes(context: Context, trackId: String): ByteArray {
        synchronized(preloadedPlaylists) { preloadedPlaylists.remove(trackId) }?.let { return it }
        return when (val stream = resolveStream(context, trackId)) {
            is ResolvedStream.Hls -> {
                synchronized(preloadedPlaylists) { preloadedPlaylists.remove(trackId) }
                stream.playlistBytes
            }
            is ResolvedStream.Direct ->
                throw IOException("Track $trackId resolved to a direct stream (${stream.url}), not HLS")
        }
    }

    /** Exchanges a Widevine [challenge] for [trackId] with Apple's web playback license endpoint. */
    fun exchangeLicense(context: Context, trackId: String, challenge: ByteArray): ByteArray {
        val (devToken, userToken) = tokens(context)
        val meta = synchronized(keyMetaByTrack) { keyMetaByTrack[trackId] }
            ?: throw IOException("Missing Widevine key URI for $trackId")
        val reqJson = licenseRequestBody(
            trackId = trackId,
            keyUri = meta.keyUri,
            challengeB64 = Base64.getEncoder().encodeToString(challenge),
        )
        val resp = postJson(meta.licenseUrl, devToken, userToken, reqJson)
        val errorCode = resp.optInt("errorCode", 0)
        val status = resp.optInt("status", 0)
        if (errorCode != 0 || status != 0) {
            throw IOException("Widevine license rejected: errorCode=$errorCode status=$status")
        }
        val licenseB64 = resp.optString("license")
        if (licenseB64.isBlank()) throw IOException("Empty Widevine license for $trackId")
        CadenceLog.i("webplay", "track=$trackId Widevine license ok")
        return Base64.getDecoder().decode(licenseB64)
    }

    private fun tokens(context: Context): Pair<String, String> {
        val amp = AmpConfig.load(context) ?: throw IOException("No MusicKit developer token")
        val userToken = SessionStore(context).load()?.accessToken?.takeIf { it.isNotBlank() }
            ?: amp.mediaUserToken
        if (userToken.isBlank()) throw IOException("No media-user-token for web playback")
        return amp.devToken to userToken
    }

    private fun postJson(url: String, devToken: String, userToken: String, payload: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $devToken")
            setRequestProperty("media-user-token", userToken)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Origin", "https://music.apple.com")
            setRequestProperty("Referer", "https://music.apple.com/")
            setRequestProperty("User-Agent", BROWSER_UA)
        }
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("POST $url -> HTTP $code")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private data class UrlProbe(val isHls: Boolean)

    private fun probeUrl(url: String): UrlProbe {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Range", "bytes=0-31")
            setRequestProperty("Origin", "https://music.apple.com")
            setRequestProperty("Referer", "https://music.apple.com/")
            setRequestProperty("User-Agent", BROWSER_UA)
        }
        return try {
            val ct = conn.contentType.orEmpty().lowercase()
            if (ct.contains("mpegurl") || ct.contains("m3u8")) return UrlProbe(isHls = true)
            if (ct.startsWith("audio/")) return UrlProbe(isHls = false)
            val buf = ByteArray(16)
            val n = runCatching { conn.inputStream.use { it.read(buf) } }.getOrDefault(0)
            val head = if (n > 0) String(buf, 0, n, Charsets.UTF_8).trimStart() else ""
            UrlProbe(isHls = head.startsWith("#EXTM3U"))
        } catch (_: Exception) {
            UrlProbe(isHls = false)
        } finally {
            conn.disconnect()
        }
    }

    private fun getText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Origin", "https://music.apple.com")
            setRequestProperty("Referer", "https://music.apple.com/")
            setRequestProperty("User-Agent", BROWSER_UA)
        }
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("GET $url -> HTTP $code")
            return text
        } finally {
            conn.disconnect()
        }
    }

    /** Builds a WidevineCencHeader protobuf (`algorithm = AESCTR`, `key_id = keyId`) for ExoPlayer's HLS parser. */
    internal fun buildWidevineCencPssh(keyId: ByteArray): ByteArray =
        byteArrayOf(0x08, 0x01, 0x12, keyId.size.toByte()) + keyId

    internal fun absolutizePlaylist(m3u8: String, baseUrl: URL): String {
        val uriRegex = Regex("""URI="([^"]+)"""")
        return m3u8.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#EXT-X-MAP:") || trimmed.startsWith("#EXT-X-MEDIA:") -> uriRegex.replace(line) { m ->
                    val abs = URL(baseUrl, m.groupValues[1]).toString()
                    """URI="$abs""""
                }
                trimmed.startsWith("#EXT-X-KEY:") && trimmed.contains("METHOD=ISO-23001-7") -> {
                    var rewritten = trimmed.replace(
                        "METHOD=ISO-23001-7",
                        """METHOD=SAMPLE-AES-CENC,KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"""",
                    )
                    val m = uriRegex.find(rewritten)
                    val b64 = m?.groupValues?.get(1).orEmpty().substringAfter("base64,", "")
                    if (b64.isNotBlank() && m != null) {
                        val keyId = Base64.getDecoder().decode(b64)
                        val protoB64 = Base64.getEncoder().encodeToString(buildWidevineCencPssh(keyId))
                        rewritten = rewritten.replaceRange(m.range, """URI="data:text/plain;base64,$protoB64"""")
                    }
                    rewritten
                }
                trimmed.startsWith("#") -> line
                else -> URL(baseUrl, trimmed).toString()
            }
        }
    }

    internal fun extractWidevineKeyUri(m3u8: String): String? {
        val uriRegex = Regex("""URI="([^"]+)"""")
        return m3u8.lineSequence()
            .filter { it.startsWith("#EXT-X-KEY:") }
            .mapNotNull { uriRegex.find(it)?.groupValues?.get(1) }
            .firstOrNull()
    }

    @Volatile private var aacDiskCache: AacCache? = null
    private val aacCacheLock = Any()

    /**
     * Process-wide decrypted `.m4a` cache for AAC-only tracks. Cold misses still stream immediately
     * via Widevine HLS; this cache fills in the background for instant replay and queue transitions.
     */
    fun aacCache(context: Context): AacCache = aacDiskCache ?: synchronized(aacCacheLock) {
        val app = context.applicationContext
        aacDiskCache ?: AacCache(
            root = java.io.File(app.cacheDir, "aac-stream"),
            fetcher = AacCache.TrackFetcher { trackId, outFile -> fetchClearM4a(app, trackId, outFile) },
            log = { CadenceLog.i("aac-cache", it) },
        ).also { aacDiskCache = it }
    }

    private fun fetchClearM4a(context: Context, trackId: String, outFile: java.io.File): Boolean {
        // FairPlay m4pAsset only accepts numeric catalogue adamIds; library uploads stream via WebPlayback.
        if (isLibraryTrackId(trackId)) return false
        if (!app.cadence.backend.engine.media.EngineDownloader.initNative(context)) return false
        val asset = app.cadence.backend.engine.media.NativeWrapper.m4pAsset(trackId) ?: return false
        val m4pTmp = java.io.File(context.cacheDir, "aac_tmp_${trackId}_${System.nanoTime()}.m4p")
        return try {
            val conn = (URL(asset.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            try {
                if (conn.responseCode !in 200..299) return false
                conn.inputStream.use { input ->
                    m4pTmp.outputStream().use { output -> input.copyTo(output) }
                }
            } finally {
                conn.disconnect()
            }
            val rc = app.cadence.backend.engine.media.NativeDrm.decryptM4pWithMeta(
                asset.decryptorCtx,
                m4pTmp.absolutePath,
                outFile.absolutePath,
                "{}",
                null,
                null,
            )
            rc == 0
        } finally {
            m4pTmp.delete()
            app.cadence.backend.engine.media.NativeWrapper.releaseM4pContext(asset.decryptorCtx)
        }
    }
}
