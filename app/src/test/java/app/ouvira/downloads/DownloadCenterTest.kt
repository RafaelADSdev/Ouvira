package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class DownloadCenterTest {
    @Test fun filtersKeepPausesSeparateFromFailuresAndHideCanceled() {
        val jobs=listOf(Transfer("a"),Transfer("b",TRANSFER_PAUSED),Transfer("c","Tente de novo"),Transfer("d",TRANSFER_CANCELED))
        fun visible(filter:DownloadFilter)=jobs.filter(filter::matches).map { it.id }
        assertEquals(listOf("a","b","c"),visible(DownloadFilter.ALL))
        assertEquals(listOf("a"),visible(DownloadFilter.PENDING))
        assertEquals(listOf("b"),visible(DownloadFilter.PAUSED))
        assertEquals(listOf("c"),visible(DownloadFilter.FAILED))
    }

    @Test fun platformPagesNeverBecomeDirectAudio() {
        assertNull(audioLink("https://music.youtube.com/foo.mp3"))
        assertNull(audioLink("https://open.spotify.com/track/foo.mp3"))
        assertNotNull(audioLink("https://example.org/arquivo.mp3"))
    }
}
