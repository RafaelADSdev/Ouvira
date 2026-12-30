package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuSearchTest {
    private fun entries(query: String, restricted: Boolean = false) =
        menuResults(query, restricted).values.flatten()

    @Test fun findsNestedPlaybackToolsUsingNaturalLanguage() {
        assertEquals("eq", entries("Como aumentar os GRÁVES?").first().route)
        assertEquals("lyrics", entries("Onde ver as letras sincronizadas?").first().route)
        assertEquals("queue", entries("reordenar próximas músicas").first().route)
        assertEquals("multiQueue", entries("criar filas separadas").first().route)
        assertEquals("listening", entries("músicas mais ouvidas").first().route)
    }

    @Test fun distinguishesImportAndOfflineActions() {
        assertEquals("downloads", entries("importar áudio por link").single().route)
        assertEquals("sources", entries("importar MP3 do celular").single().route)
        assertTrue(entries("importar playlist do Spotify").isEmpty())
        assertEquals("travel", entries("salvar músicas para ouvir sem internet").single().route)
    }

    @Test fun givesDirectionsToExistingParentScreens() {
        val backup = entries("CÓPIA DE SEGURANÇA").single()
        assertEquals("manageLibrary", backup.route)
        assertTrue(backup.hint.contains("Backup e restauração"))
        val cast = entries("transmitir para a televisão").single()
        assertEquals("cast", cast.route)
        assertTrue(cast.hint.contains("Google Cast"))
        assertEquals("profiles", entries("controle parental").single().route)
    }

    @Test fun keepsBrowseCompactAndFiltersProtectedFeaturesInSearch() {
        val browseRoutes = entries("").map { it.route }
        assertEquals(listOf("profiles", "settings", "account"), browseRoutes.take(3))
        assertTrue("listening" in browseRoutes)
        assertTrue("multiQueue" in browseRoutes)
        assertFalse(browseRoutes.any { it in setOf("sources", "eq", "lyrics", "queue", "refresh") })
        assertEquals("refresh", entries("reescanear").single().route)
        assertTrue(entries("identificar pelo microfone").isEmpty())
        assertTrue(entries("identificar microfone", restricted = true).isEmpty())
    }
}
