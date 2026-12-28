package app.ouvira

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PortableLibraryTest {
    @Test fun sharedContractExampleRestoresTheRightOccurrence() {
        val fixture=File("../docs/exemplos/biblioteca-v1.json")
        val backup=fixture.inputStream().use(::readLibraryBackup)
        val a=Song("first","manual","Ceu de manha","Lia","Dia","","a.mp3","audio/mpeg",duration=127500)
        val b=Song("other","manual","Outra faixa","Bruno","Noite","","b.mp3","audio/mpeg",duration=110000)
        val plan=planLibraryBackup(backup,LibraryIndex(listOf(b,a)),emptyList(),emptyList())
        val expected=listOf(a.id,b.id,a.id)
        assertEquals(expected,plan.playlists.single().ids)
        assertEquals(expected,plan.sessions.single().content.ids)
        assertEquals(2,plan.sessions.single().content.current)
        assertEquals(4500L,plan.sessions.single().content.position)
        assertEquals(a.id,plan.favorites.single())
        assertEquals("Lia Luz",plan.edits.single().tags.artist)
        val bytes=encodeLibraryBackup(backup)
        assertEquals(backup,readLibraryBackup(bytes.inputStream()))
        File("build/reports/portable/android.json").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }
}
