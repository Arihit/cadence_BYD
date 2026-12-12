package app.cadence.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalDownloadedMediaTest {

    @Test fun matchesByMediaStoreTagsAndPrefersExactAlbum() {
        val noAlbum = IndexedLocalTrack(
            uri = "content://media/external/audio/media/1",
            title = "晴天",
            artist = "周杰伦",
            album = null,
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
        val best = LocalTrackMatcher.findBest("晴天", "周杰伦", "叶惠美", listOf(noAlbum, exactAlbum))
        assertEquals(exactAlbum.uri, best?.uri)
    }

    @Test fun matchesByFilenameWhenTagsAreMissingButFolderOrFilenameConfirmsArtist() {
        val albumFile = IndexedLocalTrack(
            uri = "file:///storage/emulated/0/Music/Cadence/周杰伦/叶惠美/03 晴天.m4a",
            title = null,
            artist = "周杰伦",
            album = "叶惠美",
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

    @Test fun doesNotCrossMatchSameTitleWithDifferentArtistAndAlbum() {
        val downloaded = IndexedLocalTrack(
            uri = "content://media/external/audio/media/9956",
            title = "我爱祖国的蓝天",
            artist = "毛阿敏",
            album = "我爱祖国的蓝天",
            displayName = "01 我爱祖国的蓝天.m4a",
            dateAddedMs = 1_000L,
        )
        assertEquals(downloaded.uri, LocalTrackMatcher.findBest("我爱祖国的蓝天", "毛阿敏", "我爱祖国的蓝天", listOf(downloaded))?.uri)
        assertNull(LocalTrackMatcher.findBest("我爱祖国的蓝天", "佟铁鑫", "军歌精选", listOf(downloaded)))
        assertNull(LocalTrackMatcher.findBest("我爱祖国的蓝天", "毛阿敏", "完全不同的专辑", listOf(downloaded)))
    }

    @Test fun rejectsTitleOnlyFileWithNoArtistOrAlbumMetadataWhenArtistIsKnown() {
        val untagged = IndexedLocalTrack(
            uri = "file:///storage/emulated/0/Music/Cadence/01 我爱祖国的蓝天.m4a",
            title = null,
            artist = null,
            album = null,
            displayName = "01 我爱祖国的蓝天.m4a",
            dateAddedMs = 100L,
        )
        assertNull(LocalTrackMatcher.findBest("我爱祖国的蓝天", "佟铁鑫", "军歌精选", listOf(untagged)))
    }

    @Test fun extractsArtistAndAlbumFromRelativePath() {
        assertEquals("毛阿敏" to "我爱祖国的蓝天", LocalTrackMatcher.artistAlbumFromRelativePath("Music/Cadence/毛阿敏/我爱祖国的蓝天/"))
        assertEquals(null to null, LocalTrackMatcher.artistAlbumFromRelativePath("Music/Cadence/Favorite Songs/"))
        assertEquals(null to null, LocalTrackMatcher.artistAlbumFromRelativePath("Music/Cadence/"))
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
