package app.cadence.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalDownloadedMediaTest {

    @Test fun matchesByMediaStoreTagsAndPrefersExactAlbum() {
        val older = IndexedLocalTrack(
            uri = "content://media/external/audio/media/1",
            title = "晴天",
            artist = "周杰伦",
            album = "精选集",
            displayName = "01 晴天.m4a",
            dateAddedMs = 1_000L,
        )
        val exactAlbum = IndexedLocalTrack(
            uri = "content://media/external/audio/media/2",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            displayName = "03 晴天.m4a",
            dateAddedMs = 500L,
        )
        val best = LocalTrackMatcher.findBest("晴天", "周杰伦", "叶惠美", listOf(older, exactAlbum))
        assertEquals(exactAlbum.uri, best?.uri)
    }

    @Test fun matchesByFilenameWhenTagsAreMissing() {
        val albumFile = IndexedLocalTrack(
            uri = "file:///storage/emulated/0/Music/Cadence/Jay/Album/03 晴天.m4a",
            title = null,
            artist = null,
            album = null,
            displayName = "03 晴天.m4a",
            dateAddedMs = 100L,
        )
        val playlistFile = IndexedLocalTrack(
            uri = "file:///storage/emulated/0/Music/Cadence/MyList/07 Jay Chou - Seven Miles.m4a",
            title = null,
            artist = null,
            album = null,
            displayName = "07 Jay Chou - Seven Miles.m4a",
            dateAddedMs = 200L,
        )
        assertEquals(albumFile.uri, LocalTrackMatcher.findBest("晴天", "周杰伦", "叶惠美", listOf(albumFile))?.uri)
        assertEquals(playlistFile.uri, LocalTrackMatcher.findBest("Seven Miles", "Jay Chou", "Common Jasmine Orange", listOf(playlistFile))?.uri)
    }

    @Test fun ignoresUnrelatedSongs() {
        val other = IndexedLocalTrack(
            uri = "content://media/external/audio/media/9",
            title = "七里香",
            artist = "周杰伦",
            album = "七里香",
            displayName = "02 七里香.m4a",
            dateAddedMs = 100L,
        )
        assertNull(LocalTrackMatcher.findBest("晴天", "周杰伦", "叶惠美", listOf(other)))
    }
}
