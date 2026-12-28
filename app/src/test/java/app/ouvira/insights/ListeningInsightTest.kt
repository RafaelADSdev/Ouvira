package app.ouvira

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class ListeningInsightTest {
    private val a=Song("a","s","Luz","Artista","Disco","","","",local="local")
    private val b=a.copy(id="b",title="Sol",local="",remote="remote")
    private val end=LocalDate.of(2026,12,27)
    private val time=Listening("a",end.toEpochDay(),21,60000)
    private fun stats(rows:List<Listening>)=report(rows,listOf(a,b),PeriodFilter.WEEK,end)

    @Test fun offlineAndMissing(){
        assertNull(listeningInsight(stats(emptyList()),listOf(a,b),true))
        assertNull(listeningInsight(stats(listOf(time.copy(song="missing"))),listOf(a,b),true))
        assertEquals(a,listeningInsight(stats(listOf(time)),listOf(a,b),false)?.song)
    }
    @Test fun prioritizesDiscoveryOnlyFromAvailableSongs(){
        val report=stats(listOf(time))
        val result=listeningInsight(report,listOf(a,b),true)!!
        assertEquals(b,result.song)
        assertTrue(result.summary.contains("100%"))
        assertEquals(a,listeningInsight(report,listOf(a,b.copy(hidden=true)),true)?.song)
        assertEquals(a,listeningInsight(report,listOf(a,b.copy(trashed=true)),true)?.song)
    }
}
