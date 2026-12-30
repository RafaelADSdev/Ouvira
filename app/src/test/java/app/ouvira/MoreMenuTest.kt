package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class MoreMenuTest {
    private fun routes(query: String, restricted: Boolean = false) =
        menuResults(query, restricted).values.flatten().map { it.route }

    @Test fun noLostActionsOrDuplicateDestinations() {
        val all = routes(" ")
        assertEquals(19, all.size)
        assertEquals(all.toSet().size, all.size)
        assertEquals(all - setOf("cast", "pcLibrary", "friends"), routes("", true))
        assertTrue(routes("microfone").isEmpty())
        assertTrue(all.none { it in setOf("discover", "imports", "recognize", "connect", "shared", "cloudRemote") })
    }

    @Test fun matchesIntentAndAccentsWithoutChangingOrder() {
        assertEquals(listOf("manageLibrary"), routes(" BACKUP   edicoes "))
        assertEquals(listOf("about"), routes("diagnostico versao", true))
        assertEquals(listOf("cast"), routes("chromecast"))
        assertEquals(listOf("services"), routes("spotify"))
        assertEquals(listOf("travel"), routes("viagem"))
        assertTrue(routes("sem resultado aqui").isEmpty())
    }
}
