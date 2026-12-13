package app.cadence.backend.engine.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CoverCacheTest {

    @Test
    fun blobstoreSignedUrlsShareSameCoverIdAcrossTokenAndShardChanges() {
        val session1 = "https://store-033.blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/4b94448d-38ea-d184-55b2-2fa5bdd65f16/image?a=TOKEN1&e=1765500000&s=SIG1"
        val session2 = "https://store-033.blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/4b94448d-38ea-d184-55b2-2fa5bdd65f16/image?a=TOKEN2&e=1765600000&s=SIG2"
        val otherShard = "https://store-035.blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/4b94448d-38ea-d184-55b2-2fa5bdd65f16/image?a=TOKEN3&e=1765700000&s=SIG3"
        val differentCover = "https://store-033.blobstore.apple.com/sq-mq-us-033-000002/11/22/33/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/image?a=TOKEN1&e=1765500000&s=SIG1"

        val expected = "https://blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/4b94448d-38ea-d184-55b2-2fa5bdd65f16/image"
        assertEquals(expected, CoverCache.coverId(session1))
        assertEquals(expected, CoverCache.coverId(session2))
        assertEquals(expected, CoverCache.coverId(otherShard))
        assertNotEquals(CoverCache.coverId(session1), CoverCache.coverId(differentCover))
    }

    @Test
    fun mzstaticUrlsKeepBackwardCompatibleCoverIdAcrossSizesAndTemplates() {
        val small = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/48ea25f6/cover.jpg/300x300bb.jpg"
        val large = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/48ea25f6/cover.jpg/1024x1024bb.jpg"
        val template = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/48ea25f6/cover.jpg/{w}x{h}bb.jpg"
        val withQuery = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/48ea25f6/cover.jpg/300x300bb.jpg?v=2"

        val expected = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/48ea25f6/cover.jpg/srcbb.jpg"
        assertEquals(expected, CoverCache.coverId(small))
        assertEquals(expected, CoverCache.coverId(large))
        assertEquals(expected, CoverCache.coverId(template))
        assertEquals(expected, CoverCache.coverId(withQuery))
    }

    @Test
    fun nonAppleUrlsPreserveQueryParameters() {
        val imgA = "https://cdn.example.com/art?id=101"
        val imgB = "https://cdn.example.com/art?id=202"
        assertNotEquals(CoverCache.coverId(imgA), CoverCache.coverId(imgB))
        assertEquals(imgA, CoverCache.coverId(imgA))
    }

    @Test
    fun coverAtSizeNeverMutatesQueryParameters() {
        val signed = "https://store-033.blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/uuid/image?sig=12x34&exp=999"
        assertEquals(signed, CoverCache.coverAtSize(signed, "1024x1024"))
    }

    @Test
    fun sourceDownloadUrlUpgradesSquareCoversAndPreservesLandscapeBanners() {
        val square = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/cover.jpg/300x300bb.jpg"
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/48/ea/25/cover.jpg/1024x1024bb.jpg",
            CoverCache.sourceDownloadUrl(square, 1024),
        )
        val banner = "https://is1-ssl.mzstatic.com/image/thumb/Features/v4/c9/4e/63/banner.png/900x600sr.jpg"
        assertEquals(banner, CoverCache.sourceDownloadUrl(banner, 1024))
    }
}
