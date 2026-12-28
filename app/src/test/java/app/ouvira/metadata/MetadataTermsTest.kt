package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class MetadataTermsTest {
    @Test fun fileNameGivesReviewableSuggestionWithoutNoise() {
        assertEquals(MetadataTerms("Título","Artista"),suggestFromFileName("01 - Artista - Título.mp3"))
        assertEquals(MetadataTerms("Título","Artista","Álbum"),
            suggestFromFileName("Artista - Álbum - 05 - Título.flac"))
        assertEquals(MetadataTerms("Na Estrada","Lia"),
            suggestFromFileName("Lia_-_Na_Estrada_(Official_Video).mp3"))
        assertEquals(MetadataTerms("Canção (Ao Vivo)"),suggestFromFileName("Canção (Ao Vivo).m4a"))
        assertEquals(MetadataTerms("99 Luftballons"),suggestFromFileName("99 Luftballons.mp3"))
        assertEquals(MetadataTerms("007 Theme"),suggestFromFileName("007 Theme.ogg"))
        assertEquals(MetadataTerms("Sol"),suggestFromFileName("03. Sol.opus"))
    }

    @Test fun searchStartsFromKnownTagsAndNeverOffersRecordings() {
        assertEquals(MetadataTerms("Na estrada","Lia"),
            initialSearchTerms("Na estrada","Lia","Sem álbum","01.mp3"))
        assertEquals(MetadataTerms("Dia","Lia"),
            initialSearchTerms("Lia - Dia","Artista desconhecido","Sem álbum","Lia - Dia.mp3"))
        assertEquals("",initialSearchTerms("AUD-20240101-WA0001","Artista desconhecido","Sem álbum",
            "AUD-20240101-WA0001.m4a").title)
        assertEquals("",initialSearchTerms("Gravação 3","Google Drive","","Gravação 3.m4a").title)
    }

    @Test fun privateValuesAreRefused() {
        listOf("fulano@example.com","C:\\Users\\alguem","/storage/emulated/0/faixa","Music/Artista/faixa",
            "https://example.com/x","content://provider/1","doc:drive","faixa.mp3",
            "123e4567-e89b-12d3-a456-426614174000","1AbCdEfGhIjKlMnOpQrStUvWxYz012345","5511912345678")
            .forEach { value ->
                assertNotNull(value,MetadataTerms(value).problem())
                assertNotNull(value,MetadataTerms("Sol",value).problem())
                assertNotNull(value,MetadataTerms("Sol",album=value).problem())
            }
        assertNotNull(MetadataTerms("abc123").problem(listOf("abc123")))
        assertNotNull(MetadataTerms(" ").problem())
        assertNotNull(MetadataTerms("a".repeat(201)).problem())
        assertNotNull(MetadataTerms("duas\nlinhas").problem())
        listOf("AC/DC","1999","Yesterday","Sol, Pt. 2","Anti-Hero").forEach {
            assertNull(it,MetadataTerms(it).problem(listOf("doc:drive","")))
        }
    }
}
