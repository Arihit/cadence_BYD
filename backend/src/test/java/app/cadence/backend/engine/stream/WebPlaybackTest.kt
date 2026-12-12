package app.cadence.backend.engine.stream

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.util.Base64

class WebPlaybackTest {

    @Test
    fun libraryTrackUsesUniversalLibraryIdAndIsLibraryFlag() {
        assertTrue(WebPlayback.isLibraryTrackId("i.AbCdEf123"))
        assertTrue(WebPlayback.isLibraryTrackId("a.987654"))
        assertFalse(WebPlayback.isLibraryTrackId("653818297"))

        val libReq = JSONObject(WebPlayback.playbackRequestBody("i.AbCdEf123"))
        assertEquals("i.AbCdEf123", libReq.getString("universalLibraryId"))
        assertTrue(libReq.getBoolean("isLibrary"))
        assertFalse(libReq.has("salableAdamId"))

        val subReq = JSONObject(WebPlayback.playbackRequestBody("a.987654"))
        assertEquals(987654L, subReq.getLong("subscriptionAdamId"))
        assertTrue(subReq.getBoolean("isLibrary"))

        val catReq = JSONObject(WebPlayback.playbackRequestBody("653818297"))
        assertEquals("653818297", catReq.getString("salableAdamId"))
        assertFalse(catReq.has("universalLibraryId"))
        assertFalse(catReq.has("isLibrary"))

        val libLic = JSONObject(WebPlayback.licenseRequestBody("i.AbCdEf123", "data:;base64,AA==", "Y2hhbA=="))
        assertTrue(libLic.getBoolean("isLibrary"))
        assertEquals("i.AbCdEf123", libLic.getString("adamId"))

        val catLic = JSONObject(WebPlayback.licenseRequestBody("653818297", "data:;base64,AA==", "Y2hhbA=="))
        assertFalse(catLic.getBoolean("isLibrary"))
        assertEquals("653818297", catLic.getString("adamId"))
    }

    @Test
    fun selectAssetPrefersClearDirectAudioForLibraryAndHlsForCatalog() {
        val song = JSONObject(
            """
            {
              "hls-key-server-url": "https://license.apple.com/song",
              "assets": [
                {"flavor": "28:prog", "URL": "https://cdn.apple.com/track.m4a"},
                {"flavor": "28:ctrp64", "URL": "https://cdn.apple.com/64.m3u8"},
                {"flavor": "28:ctrp256", "URL": "https://cdn.apple.com/256.m3u8"}
              ]
            }
            """.trimIndent()
        )
        val pickedCatalog = WebPlayback.selectAsset(song, isLibrary = false)!!
        assertEquals("https://cdn.apple.com/256.m3u8", pickedCatalog.url)
        assertTrue(pickedCatalog.isHls)
        assertEquals("https://license.apple.com/song", pickedCatalog.licenseUrl)

        val pickedLibrary = WebPlayback.selectAsset(song, isLibrary = true)!!
        assertEquals("https://cdn.apple.com/track.m4a", pickedLibrary.url)
        assertFalse(pickedLibrary.isHls)

        val fallbackSong = JSONObject(
            """
            {
              "assets": [
                {"flavor": "28:fp", "URL": "https://cdn.apple.com/track.m4p"},
                {"flavor": "32:ctrp128", "URL": "https://cdn.apple.com/128.m3u8", "license-url": "https://license.apple.com/asset"}
              ]
            }
            """.trimIndent()
        )
        val pickedFallback = WebPlayback.selectAsset(fallbackSong, isLibrary = true)!!
        assertEquals("https://cdn.apple.com/128.m3u8", pickedFallback.url)
        assertTrue(pickedFallback.isHls)
        assertEquals("https://license.apple.com/asset", pickedFallback.licenseUrl)
    }

    @Test
    fun absolutizeRewritesIsoKeyToWidevineCencAndResolvesRelativeUris() {
        val raw = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-KEY:METHOD=ISO-23001-7,URI="data:;base64,AAAAAF18sc4AHXdf4kPQQQ=="
            #EXT-X-MAP:URI="mzaf_123.aac.wa.mp4",BYTERANGE="1338@0"
            #EXTINF:9.98,
            #EXT-X-BYTERANGE:353997@1338
            mzaf_123.aac.wa.mp4
        """.trimIndent()

        assertEquals("data:;base64,AAAAAF18sc4AHXdf4kPQQQ==", WebPlayback.extractWidevineKeyUri(raw))

        val base = URL("https://aod-ssl.itunes.apple.com/assets/test.m3u8")
        val out = WebPlayback.absolutizePlaylist(raw, base)

        assertFalse(out.contains("METHOD=ISO-23001-7"))
        assertTrue(out.contains("""METHOD=SAMPLE-AES-CENC,KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed""""))

        val keyId = Base64.getDecoder().decode("AAAAAF18sc4AHXdf4kPQQQ==")
        val expectedProto = Base64.getEncoder().encodeToString(WebPlayback.buildWidevineCencPssh(keyId))
        assertTrue(out.contains("""URI="data:text/plain;base64,$expectedProto""""))
        assertTrue(out.contains("""#EXT-X-MAP:URI="https://aod-ssl.itunes.apple.com/assets/mzaf_123.aac.wa.mp4",BYTERANGE="1338@0""""))
        assertTrue(out.lines().last() == "https://aod-ssl.itunes.apple.com/assets/mzaf_123.aac.wa.mp4")
    }
}
