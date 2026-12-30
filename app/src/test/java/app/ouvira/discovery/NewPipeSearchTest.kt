package app.ouvira

import com.grack.nanojson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class NewPipeSearchTest {
    private fun result(fields: String) = newPipeRecording(
        JsonParser.`object`().from("""{"videoId":"Exemplo1234",$fields}""")
    )

    @Test fun extractsTitleChannelCanonicalUrlAndDurationUsingLibrary() {
        val item = result("""
            "title":{"runs":[{"text":"Som "},{"text":"de teste"}]},
            "longBylineText":{"runs":[{"text":"Canal de teste"}]},
            "lengthText":{"simpleText":"1:02:03"}
        """)!!
        assertEquals("Som de teste", item.title)
        assertEquals("Canal de teste", item.artist)
        assertEquals(3723000L, item.durationMs)
        assertEquals("https://www.youtube.com/watch?v=Exemplo1234", item.pageUrl)
        assertEquals(OnlineService.YOUTUBE, item.service)
    }

    @Test fun missingOrUnknownDurationStillReturnsPublicVideo() {
        val item = result(""""title":{"simpleText":"Teste"},"lengthText":{"simpleText":"ao vivo"}""")!!
        assertEquals(0L, item.durationMs)
        assertEquals("", item.artist)
        assertEquals("Teste", item.title)
    }

    @Test fun filtersPrivateAndDeletedItemsAndInvalidTitles() {
        for (title in listOf("[Private video]", "[Deleted video]", "", "   ")) {
            assertNull(result(""""title":{"simpleText":"$title"}"""))
        }
        assertNull(result(""""ownerText":{"simpleText":"Canal"}"""))
    }
}
