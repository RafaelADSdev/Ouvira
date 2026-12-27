package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    @Test fun accentInsensitiveSearch(){
        assertTrue("Em Órbita".folded().contains("orbita"))
        assertEquals("coracao","Coração".folded())
    }
    @Test fun lyricsAreSortedAndMultipleTagsAndOffsetsWork(){
        val lines=parseLyrics("[ar:Teste]\n[offset:100]\n[00:10.5][00:30.005]Segunda\n[00:03.25]Primeira")
        assertEquals(listOf(3150L,10400L,29905L),lines.map {it.time})
        assertEquals("Segunda",lines.last().line)
    }
    @Test fun malformedLyricsDontCrash(){
        assertTrue(parseLyrics("[99:99.10]inválida\n[999999999999:00.00]inválida").isEmpty())
    }
    @Test fun clockHandlesLongAndNegative(){
        assertEquals("0:00",millisText(-100))
        assertEquals("1:00:05",millisText(3605000))
    }
    @Test fun skipPreservesExistingPlaylist(){
        val order=listOf(1,2,3)
        assertEquals(NetworkChoice(2,emptyList()),offlineChoice(order,OfflineRule.SKIP){it==2})
        assertEquals(listOf(1,2,3),order)
    }
    @Test fun recoverTracksInOrder(){
        assertEquals(NetworkChoice(3,listOf(1,2)),offlineChoice(listOf(1,2,3),OfflineRule.RECOVER){it==3})
    }
    @Test fun waitStopsBeforeFirstMissing(){
        assertEquals(NetworkChoice(null,listOf(1)),offlineChoice(listOf(1,2),OfflineRule.WAIT){it==2})
    }
    @Test fun repeatCannotSpinForever(){
        assertEquals(NetworkChoice(null,listOf(1,2)),offlineChoice(listOf(1,2,1,2),OfflineRule.RECOVER){false})
        assertNull(offlineChoice(emptyList(),OfflineRule.SKIP){true}.next)
    }
    @Test fun noDeletionWithoutEvidence(){
        for(rule in DeleteRule.entries) {
            assertFalse(shouldDelete(rule,false,true))
            assertFalse(shouldDelete(rule,true,false))
            assertEquals(rule==DeleteRule.REMOVE,shouldDelete(rule,true,true))
        }
    }
    @Test fun allDownloadRules(){
        for(i in 0 until 32){
            fun bit(n:Int)=i and (1 shl n)!=0
            val allowed=needsDownload(bit(0),bit(1),bit(2),bit(3),bit(4))
            assertEquals(bit(0) && !bit(1) && i>=4,allowed)
        }
    }
    @Test fun tripDownloadsOnlyMissing(){
        val items=(1..60).filter { needsDownload(true,it<=45,true,true,false) }
        assertEquals((46..60).toList(),items)
    }
    @Test fun unsafeNamesCannotEscape(){
        assertFalse(safeName("../música.flac").contains('/'))
        assertEquals("Música",safeName(".."))
    }
}
