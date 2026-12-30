package app.ouvira

import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class PersonalImportUiTest {
    @Test fun queueStateChoosesTheOnlyValidCommand() {
        assertEquals(TransferCommand.RESUME,personalCommand("paused"))
        assertEquals(TransferCommand.RETRY,personalCommand("failed"))
        for(state in listOf("queued","running","converting","checking","waiting"))
            assertEquals(TransferCommand.PAUSE,personalCommand(state))
    }

    @Test fun statusShowsKnownProgressAndCause() {
        assertEquals("Baixando • 40%",personalStatus("running",40,""))
        assertEquals("Baixando",personalStatus("running",-1,""))
        assertEquals("Falhou • Sem espaço",personalStatus("failed",-1,"Sem espaço"))
    }

    @Test fun confirmationNamesTheFileAndFormat() {
        assertEquals("Mar de vidro",personalTitle(URI("https://example.org/a/Mar%20de%20vidro.flac")))
        assertEquals("Original",personalFormat(0))
        assertEquals("MP3 192 kbps",personalFormat(192))
    }
}
