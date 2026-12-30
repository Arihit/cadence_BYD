package app.cadence.backend.engine

import app.cadence.backend.lyrics.LrcParser
import app.cadence.backend.model.Lyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtmlTranslationTest {

    @Test
    fun parsesAppleHeaderTranslationsAndAttachesToMatchingLines() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head>
                <metadata>
                  <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                    <translations>
                      <translation type="subtitle" xml:lang="ja">
                        <text for="L1">こんにちは世界</text>
                      </translation>
                      <translation type="subtitle" xml:lang="zh-Hans">
                        <text for="L1">你好世界</text>
                        <text for="L2">我爱这首歌 <span ttm:role="x-bg">(爱这首歌)</span></text>
                      </translation>
                    </translations>
                  </iTunesMetadata>
                </metadata>
              </head>
              <body>
                <div>
                  <p begin="10.000" end="13.000" itunes:key="L1" ttm:agent="v1">
                    <span begin="10.000" end="11.500">Hello</span>
                    <span begin="11.500" end="13.000">world</span>
                  </p>
                  <p begin="14.000" end="17.000" itunes:key="L2" ttm:agent="v1">I love this song</p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val lrc = Ttml.toLrc(ttml, preferredLang = "zh-Hans-CN")
        val parsed = LrcParser.parse(lrc) as Lyrics.Synced
        assertEquals(2, parsed.lines.size)
        assertEquals("Hello world", parsed.lines[0].text)
        assertEquals("你好世界", parsed.lines[0].translation)
        assertEquals("I love this song", parsed.lines[1].text)
        assertEquals("我爱这首歌 (爱这首歌)", parsed.lines[1].translation)
    }

    @Test
    fun parsesAmllInlineTranslationAndStripsRomanizationFromMainText() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:05.000" end="00:09.000">
                    <span begin="00:05.000" end="00:07.000">夢ならば</span>
                    <span begin="00:07.000" end="00:09.000">どれほど</span>
                    <span ttm:role="x-roman">yume naraba dorehodo</span>
                    <span ttm:role="x-translation" xml:lang="zh-CN">如果这一切都是梦该有多好</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val lrc = Ttml.toLrc(ttml, preferredLang = "zh-Hans-CN")
        val parsed = LrcParser.parse(lrc) as Lyrics.Synced
        assertEquals(1, parsed.lines.size)
        assertEquals("夢ならば どれほど", parsed.lines[0].text)
        assertEquals("如果这一切都是梦该有多好", parsed.lines[0].translation)
    }

    @Test
    fun suppressesIdenticalTranslationForNativeChineseLyrics() {
        val ttml = """
            <tt>
              <head><metadata><iTunesMetadata>
                <translations>
                  <translation type="subtitle" xml:lang="zh-Hans">
                    <text for="L1">我爱祖国的蓝天</text>
                  </translation>
                </translations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="5.0" end="9.0" itunes:key="L1">我爱祖国的蓝天</p>
              </div></body>
            </tt>
        """.trimIndent()

        val lrc = Ttml.toLrc(ttml, preferredLang = "zh-Hans-CN")
        val parsed = LrcParser.parse(lrc) as Lyrics.Synced
        assertEquals(1, parsed.lines.size)
        assertNull(parsed.lines[0].translation)
        assertTrue(parsed.lines.none { !it.translation.isNullOrBlank() })
    }
}
