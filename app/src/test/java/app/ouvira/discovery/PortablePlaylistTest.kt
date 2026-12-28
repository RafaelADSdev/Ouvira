package app.ouvira

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],manifest=Config.NONE,application=android.app.Application::class)
class PortablePlaylistTest {
    @Test fun restoresOnlyTheChosenOccurrence(){
        val data=requireNotNull(javaClass.getResourceAsStream("/portable-v1.json")).use { it.readBytes() }
        val lists=ImportBackup.read(data)
        val entries=lists.single().entries
        assertEquals(listOf("Manhã","","Manhã"),entries.map{it.track.title})
        assertNull(entries.first().choice)
        assertEquals("YouTube a1234567890",entries[1].track.reference)
        assertEquals("Manhã (ao vivo)",entries.last().choice?.recording?.title)
        assertEquals(lists,ImportBackup.read(ImportBackup.write(lists).toByteArray()))
    }
}
