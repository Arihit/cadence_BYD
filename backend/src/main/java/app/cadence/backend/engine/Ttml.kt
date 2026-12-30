package app.cadence.backend.engine

/**
 * Apple returns lyrics as TTML; Cadence's renderer speaks LRC (word timing, voices,
 * background vocals, and translations). This converts the subset Apple and AMLL send:
 *
 *   <p begin="12.345" end="15.0" itunes:key="L1" ttm:agent="v1"><span begin="12.345" end="12.9">Word</span>...</p>
 *
 * into `[00:12.34]v1:<00:12.34>Word <00:12.90>...` (plus optional `[tr:...]` line for translations),
 * which LrcParser understands.
 *
 * Supports both:
 * 1. Official Apple Music `ttmlLocalizations` header blocks:
 *    `<translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">...</text></translation></translations>`
 * 2. Community AMLL inline spans:
 *    `<span ttm:role="x-translation" xml:lang="zh-CN">...</span>` (while stripping `x-roman` spans from main text).
 */
object Ttml {
    private val paragraph = Regex("<p\\b([^>]*)>(.*?)</p>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val span = Regex("<span\\b([^>]*)>(.*?)</span>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val translationBlock = Regex("<translation\\b([^>]*)>(.*?)</translation>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val translationText = Regex("<text\\b([^>]*)>(.*?)</text>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val beginAttr = Regex("\\bbegin=\"([^\"]+)\"")
    private val agentAttr = Regex("\\bttm:agent=\"([^\"]+)\"")
    private val keyAttr = Regex("\\b(?:itunes:key|xml:id)=\"([^\"]+)\"")
    private val forAttr = Regex("\\bfor=\"([^\"]+)\"")
    private val langAttr = Regex("\\b(?:xml:)?lang=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val roleAttr = Regex("\\bttm:role=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val lineBreak = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
    private val anyTag = Regex("<[^>]+>")
    private val ws = Regex("\\s+")
    private val wordStampStrip = Regex("<\\d{2}:\\d{2}\\.\\d{2}>")

    fun toLrc(ttml: String, preferredLang: String = "zh-Hans"): String {
        val headerTranslations = parseHeaderTranslations(ttml, preferredLang)
        val sb = StringBuilder()
        for (m in paragraph.findAll(ttml)) {
            val attrs = m.groupValues[1]
            val rawBody = m.groupValues[2]
            val begin = seconds(attrs) ?: continue
            val voice = agentAttr.find(attrs)?.groupValues?.get(1)?.takeIf { it != "v0" }
            val lineKey = keyAttr.find(attrs)?.groupValues?.get(1)

            // Extract inline x-translation spans (AMLL format) and drop x-roman spans before reading lyric words.
            var inlineTr: String? = null
            var inlineTrScore = -1
            val body = span.replace(rawBody) { sm ->
                val sa = sm.groupValues[1]
                val role = roleAttr.find(sa)?.groupValues?.get(1)?.lowercase()
                when (role) {
                    "x-translation" -> {
                        val trText = normalizeText(clean(sm.groupValues[2]))
                        if (trText.isNotEmpty()) {
                            val score = langMatchScore(langAttr.find(sa)?.groupValues?.get(1), preferredLang)
                            if (score > inlineTrScore) {
                                inlineTrScore = score
                                inlineTr = trText
                            }
                        }
                        ""
                    }
                    "x-roman" -> ""
                    else -> sm.value
                }
            }

            val text = StringBuilder()
            var cursor = 0
            for (s in span.findAll(body)) {
                // any loose text between spans belongs to the line
                text.append(clean(body.substring(cursor, s.range.first)))
                s.groupValues[1].let { sa ->
                    val sb1 = seconds(sa)
                    if (sb1 != null) text.append('<').append(stamp(sb1)).append('>')
                }
                text.append(clean(s.groupValues[2]))
                cursor = s.range.last + 1
            }
            text.append(clean(body.substring(cursor)))
            val line = normalizeText(text.toString())
            if (line.isEmpty()) continue
            sb.append('[').append(stamp(begin)).append(']')
            if (voice != null) sb.append(voice).append(':')
            sb.append(line).append('\n')

            val plainOriginal = normalizeText(wordStampStrip.replace(line, " "))
            val translation = (lineKey?.let(headerTranslations::get) ?: inlineTr)
                ?.takeIf { it.isNotBlank() && !it.equals(plainOriginal, ignoreCase = true) }
            if (translation != null) {
                sb.append("[tr:").append(translation).append("]\n")
            }
        }
        return sb.toString()
    }

    /** Extracts `<translations><translation ...><text for="L1">...</text>` from Apple TTML head metadata. */
    internal fun parseHeaderTranslations(ttml: String, preferredLang: String = "zh-Hans"): Map<String, String> {
        var bestScore = -1
        var bestMap: Map<String, String> = emptyMap()
        for (block in translationBlock.findAll(ttml)) {
            val lang = langAttr.find(block.groupValues[1])?.groupValues?.get(1)
            val score = langMatchScore(lang, preferredLang)
            if (score <= bestScore) continue
            val map = LinkedHashMap<String, String>()
            for (t in translationText.findAll(block.groupValues[2])) {
                val key = forAttr.find(t.groupValues[1])?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: continue
                val value = normalizeText(clean(t.groupValues[2]))
                if (value.isNotEmpty()) map[key] = value
            }
            if (map.isNotEmpty()) {
                bestScore = score
                bestMap = map
            }
        }
        return bestMap
    }

    private fun langMatchScore(candidate: String?, preferred: String): Int {
        val c = candidate.orEmpty().trim().lowercase().replace('_', '-')
        val p = preferred.trim().lowercase().replace('_', '-')
        if (c.isEmpty()) return 1
        if (p.isEmpty()) return 1
        if (c == p) return 100
        val pBase = p.substringBefore('-')
        val cBase = c.substringBefore('-')
        if (pBase == "zh" && cBase == "zh") {
            val wantHant = "hant" in p || p.endsWith("-tw") || p.endsWith("-hk") || p.endsWith("-mo")
            val isHant = "hant" in c || c.endsWith("-tw") || c.endsWith("-hk") || c.endsWith("-mo")
            return if (wantHant == isHant) 90 else 70
        }
        if (cBase == pBase) return 80
        return 10
    }

    private fun normalizeText(s: String): String = ws.replace(s, " ").trim()

    private fun clean(raw: String): String = decode(
        raw.replace(lineBreak, " ").replace(anyTag, "")
    )

    private fun decode(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")
        .replace("&nbsp;", " ")

    private fun seconds(attrs: String): Double? =
        beginAttr.find(attrs)?.groupValues?.get(1)?.let { it.split(':').let { p -> parseClock(p) } }

    /** TTML timestamps are `mm:ss.mmm` or `hh:mm:ss.mmm`. */
    private fun parseClock(parts: List<String>): Double? = runCatching {
        when (parts.size) {
            3 -> parts[0].toDouble() * 3600 + parts[1].toDouble() * 60 + parts[2].toDouble()
            2 -> parts[0].toDouble() * 60 + parts[1].toDouble()
            else -> parts[0].toDouble()
        }
    }.getOrNull()

    private fun stamp(seconds: Double): String {
        val totalMs = (seconds * 1000).toLong().coerceAtLeast(0)
        val m = totalMs / 60_000
        val s = (totalMs % 60_000) / 1000
        val cs = (totalMs % 1000) / 10
        return "%02d:%02d.%02d".format(m, s, cs)
    }
}
