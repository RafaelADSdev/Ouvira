package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class MoreMenuTest {
    private fun routes(query: String, restricted: Boolean = false) =
        menuResults(query, restricted).values.flatten().map { it.route }

    @Test fun noLostActionsOrDuplicateDestinations() {
        val all = routes(" ")
        assertEquals(18, all.size)
        assertEquals(all.toSet().size, all.size)
        assertEquals(all - "recognize", routes("", true))
        assertTrue(routes("microfone", true).isEmpty())
    }

    @Test fun matchesIntentAndAccentsWithoutChangingOrder() {
        assertEquals(listOf("manageLibrary"), routes(" BACKUP   edicoes "))
        assertEquals(listOf("about"), routes("diagnostico versao", true))
        assertEquals(listOf("connect"), routes("chromecast"))
        assertEquals(listOf("discover", "imports"), routes("spotify"))
        assertEquals(listOf("downloads"), routes("viagem"))
        assertTrue(routes("sem resultado aqui").isEmpty())
    }
}
