package app.cadence.backend.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowseCategoriesParsingTest {

    @Test
    fun parsesOfficialAppleMusicBrowseCategoriesAndSkipsNonCuratorItems() {
        val html = """
            <html><body>
            <script type="application/json" id="serialized-server-data">
            {
              "data": [{
                "data": {
                  "sections": [
                    {"id": "top-search-section", "items": []},
                    {
                      "id": "browse-category-bricks-123",
                      "items": [
                        {
                          "title": "粤语流行",
                          "artwork": {
                            "dictionary": {
                              "bgColor": "e46689",
                              "textColor1": "000000",
                              "textColor3": "34171f",
                              "url": "https://is1-ssl.mzstatic.com/image/thumb/Features/v4/c9/4e/63/banner.png/{w}x{h}{c}.{f}"
                            }
                          },
                          "contentDescriptor": {
                            "kind": "appleCurator",
                            "identifiers": {"storeAdamID": "1019398918"}
                          }
                        },
                        {
                          "title": "排行榜",
                          "artwork": {
                            "dictionary": {
                              "bgColor": "112233",
                              "url": "https://is1-ssl.mzstatic.com/image/thumb/Features/v4/charts.png/{w}x{h}{c}.{f}"
                            }
                          },
                          "contentDescriptor": {
                            "kind": "editorialItem",
                            "identifiers": {"storeAdamID": "1514706977"}
                          }
                        }
                      ]
                    }
                  ]
                }
              }]
            }
            </script>
            </body></html>
        """.trimIndent()

        val categories = Mapping.browseCategoriesFromSearchHtml(html)
        assertEquals(1, categories.size)
        val cat = categories.first()
        assertEquals("1019398918", cat.id)
        assertEquals("1019398918", cat.curatorId)
        assertEquals("粤语流行", cat.title)
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/Features/v4/c9/4e/63/banner.png/900x600sr.jpg",
            cat.cover,
        )
        assertTrue(cat.colors.isNotEmpty())
    }
}
