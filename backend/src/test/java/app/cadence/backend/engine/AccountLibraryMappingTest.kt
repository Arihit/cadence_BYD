package app.cadence.backend.engine

import app.cadence.backend.model.AccountLibrary
import app.cadence.backend.model.Catalog
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Account-library pages, in the shape the live `/v1/me/library/{songs,albums,artists}` returns. */
class AccountLibraryMappingTest {
    private fun page(rows: String, next: Boolean) =
        JSONObject("""{"data":[$rows]${if (next) ""","next":"/v1/me/library/songs?offset=100"""" else ""},"meta":{"total":3}}""")

    private val matched = """{"id":"i.YJMz","type":"library-songs","attributes":{"name":"Take On Me"},
        "relationships":{"catalog":{"data":[{"id":"653818297","type":"songs","attributes":{"name":"Take On Me","artistName":"a-ha"}}]}}}"""
    private val uploaded = """{"id":"i.UPLD","type":"library-songs","attributes":{"name":"My upload"},
        "relationships":{"catalog":{"data":[]}}}"""
    private val uploadedPlayable = """{"id":"i.PLAY","type":"library-songs","attributes":{"name":"My playable upload","artistName":"Indie","albumName":"Demo","playParams":{"id":"i.PLAY","kind":"song","isLibrary":true}},
        "relationships":{"catalog":{"data":[]}}}"""
    private val noRelationships = """{"id":"i.NONE","type":"library-songs","attributes":{"name":"Old"}}"""
    private val stub = """{"id":"i.STUB","type":"library-songs","attributes":{"name":"Stub"},
        "relationships":{"catalog":{"data":[{"id":"99","type":"songs"}]}}}"""

    @Test
    fun onlyRowsWithAPlayableCatalogueCounterpartAreKept() {
        val counterparts = Mapping.catalogCounterparts(page("$matched,$uploaded,$noRelationships,$stub", next = true))
        assertEquals(listOf("653818297"), counterparts.map { it.getString("id") })
        assertTrue(Mapping.catalogCounterparts(JSONObject("{}")).isEmpty())
    }

    @Test
    fun libraryItemsFallBackToPlayableUploadedSongs() {
        val items = Mapping.libraryItems(page("$matched,$uploaded,$uploadedPlayable,$noRelationships,$stub", next = false))
        assertEquals(listOf("653818297", "i.PLAY"), items.map { it.getString("id") })
    }

    @Test
    fun ratingsPathRoutesLibrarySongsSeparatelyFromCatalogSongs() {
        assertEquals("ratings/songs/653818297", AmpEngine.ratingsPath("653818297"))
        assertEquals("ratings/library-songs/i.PLAY", AmpEngine.ratingsPath("i.PLAY"))
        assertEquals("favorites?ids%5Bsongs%5D=653818297", AmpEngine.favoritesPostPath("653818297"))
        assertEquals("favorites?ids%5Blibrary-songs%5D=i.PLAY", AmpEngine.favoritesPostPath("i.PLAY"))
    }

    @Test
    fun favouritesPlaylistIdHandlesMultipleReadOnlyPlaylists() {
        val data = org.json.JSONArray(
            """
            [
              {"id":"p.replay","type":"library-playlists","attributes":{"name":"Replay 2026","canEdit":false,"canDelete":false}},
              {"id":"p.favs","type":"library-playlists","attributes":{"name":"喜爱的歌曲","canEdit":false,"canDelete":false}}
            ]
            """.trimIndent(),
        )
        assertEquals("lp:p.favs", Mapping.favouritesPlaylistId(data))
    }

    @Test
    fun theAccountLibrarySurvivesTheDiskCacheAndOldSnapshotsStillLoad() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val doc = Catalog(emptyList(), emptyList(), emptyList(), emptyList(), AccountLibrary(setOf("1"), setOf("2"), setOf("ar:X")))
        assertEquals(doc.account, json.decodeFromString(Catalog.serializer(), json.encodeToString(Catalog.serializer(), doc)).account)
        val old = """{"artists":[],"albums":[],"tracks":[],"playlists":[]}"""
        assertEquals(AccountLibrary.EMPTY, json.decodeFromString(Catalog.serializer(), old).account)
    }
}
