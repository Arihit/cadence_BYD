package app.cadence.backend.engine.media

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared cover-art URL normalization and disk cache helpers used by both the UI loader
 * (`CoverLoader`) and the offline downloader (`EngineDownloader`).
 *
 * Apple catalog artwork URLs (`*.mzstatic.com`) are static templates with a `<w>x<h>` size token,
 * whereas user-uploaded iCloud library artwork URLs (`store-XXX.blobstore.apple.com/.../image?...`)
 * carry ephemeral signed query parameters that change on every API refresh. Stripping ephemeral
 * query strings and shard prefixes for Apple artwork hosts ensures the same cover keeps one stable
 * cache key across restarts, page switches, and offline downloads.
 */
object CoverCache {
    private val ARTWORK_SIZE_TOKEN = Regex("""\d{2,5}x\d{2,5}""")
    private val BLOBSTORE_SHARD_HOST = Regex("""^store-\d+\.blobstore\.apple\.com$""", RegexOption.IGNORE_CASE)
    private const val MAX_CACHE_BYTES = 128L * 1024 * 1024
    private val trimmedThisSession = AtomicBoolean(false)

    /**
     * Rewrites the last `<w>x<h>` size token in the URL path (never touching `?query` or `#fragment`,
     * so signed query tokens on `blobstore.apple.com` can never be corrupted).
     */
    fun coverAtSize(url: String?, size: String): String? = url?.let { u ->
        val cut = u.indexOfAny(charArrayOf('?', '#'))
        val base = if (cut >= 0) u.substring(0, cut) else u
        val suffix = if (cut >= 0) u.substring(cut) else ""
        val token = ARTWORK_SIZE_TOKEN.findAll(base).lastOrNull() ?: return u
        base.substring(0, token.range.first) + size + base.substring(token.range.last + 1) + suffix
    }

    /**
     * Source download URL for the disk cache: upgrades square covers (`w == h`) to [squareSize],
     * while preserving non-square editorial banners (e.g. `900x600sr.jpg`) so their landscape
     * framing is not cropped into a square.
     */
    fun sourceDownloadUrl(url: String, squareSize: Int = 1024): String {
        val cut = url.indexOfAny(charArrayOf('?', '#'))
        val base = if (cut >= 0) url.substring(0, cut) else url
        val token = ARTWORK_SIZE_TOKEN.findAll(base).lastOrNull() ?: return url
        val dims = token.value.split('x')
        if (dims.size == 2 && dims[0] != dims[1]) return url
        return coverAtSize(url, "${squareSize}x$squareSize") ?: url
    }

    /**
     * Size- and signature-independent identity of a cover URL so every size and signed refresh of
     * the same Apple cover shares one disk and memory cache entry.
     *
     * Non-Apple URLs keep their query string intact so query-keyed image endpoints never collide.
     */
    fun coverId(url: String): String {
        val withSrc = (coverAtSize(url, "src") ?: url).replace("{w}x{h}", "src")
        val schemeEnd = withSrc.indexOf("://")
        if (schemeEnd <= 0) return withSrc
        val scheme = withSrc.substring(0, schemeEnd).lowercase()
        val afterScheme = withSrc.substring(schemeEnd + 3)
        val cut = afterScheme.indexOfAny(charArrayOf('?', '#'))
        val authorityAndPath = if (cut >= 0) afterScheme.substring(0, cut) else afterScheme
        val pathStart = authorityAndPath.indexOf('/')
        val authority = if (pathStart >= 0) authorityAndPath.substring(0, pathStart) else authorityAndPath
        val rawPath = if (pathStart >= 0) authorityAndPath.substring(pathStart) else ""
        val host = authority.substringBefore(':').lowercase()
        val portPart = if (':' in authority) ":${authority.substringAfter(':')}" else ""

        val isBlobstore = host == "blobstore.apple.com" || host.endsWith(".blobstore.apple.com")
        val isMzstatic = host == "mzstatic.com" || host.endsWith(".mzstatic.com")
        if (!isBlobstore && !isMzstatic) return withSrc

        val normalizedHost = if (BLOBSTORE_SHARD_HOST.matches(host)) "blobstore.apple.com" else host
        return "$scheme://$normalizedHost$portPart$rawPath"
    }

    fun cacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, "covers").apply { mkdirs() }

    fun sourceFileForId(context: Context, id: String): File =
        File(cacheDir(context), Integer.toHexString(id.hashCode()) + ".jpg")

    fun sourceFile(context: Context, url: String): File =
        sourceFileForId(context, coverId(url))

    fun hasCachedSource(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val file = sourceFile(context, url)
        return file.isFile && file.length() > 0L
    }

    /**
     * Atomically seeds the shared cover disk cache with already-available image bytes (for example
     * from a track download or an already-downloaded local audio file's embedded artwork).
     * Returns true if a new cache file was written.
     */
    fun seedCoverBytes(context: Context, url: String?, bytes: ByteArray?): Boolean {
        if (url.isNullOrBlank() || bytes == null || bytes.isEmpty()) return false
        val dest = sourceFile(context, url)
        if (dest.isFile && dest.length() > 0L) return false
        return runCatching {
            val tmp = File(dest.parentFile, "${dest.name}.${System.nanoTime()}.tmp")
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            trimCacheOnce(context)
            true
        }.getOrDefault(false)
    }

    /** Caps `cacheDir/covers` at [MAX_CACHE_BYTES] once per session by evicting oldest-touched files. */
    fun trimCacheOnce(context: Context) {
        if (!trimmedThisSession.compareAndSet(false, true)) return
        runCatching {
            val files = cacheDir(context).listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= MAX_CACHE_BYTES) return
            val target = (MAX_CACHE_BYTES * 3) / 4
            for (f in files.sortedBy { it.lastModified() }) {
                if (total <= target) break
                val len = f.length()
                if (f.delete()) total -= len
            }
        }
    }
}
