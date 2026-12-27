package app.ouvira

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class ListeningTest {
    private val song=Song("a","f","Sol","Ana","Ar","f","a","audio/mpeg")
    @Test fun meterSplitsMidnightAndExcludesPausedTime(){
        val meter=ListeningMeter()
        val midnight=Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        fun tick(id:String,t:Long,force:Boolean=true)=meter.update(id,t,midnight+t-4000,ZoneOffset.UTC,force)
        assertTrue(tick("a",0).isEmpty())
        assertTrue(tick("a",2000,false).isEmpty())
        val rows=tick("b",6000)
        assertEquals(listOf(23,0),rows.map{it.hour})
        assertEquals(listOf(4000L,2000L),rows.map{it.ms})
        assertEquals(rows.first().day+1,rows.last().day)
        assertEquals("b",tick("",7000).single().song)
        assertTrue(tick("b",50000).isEmpty())
        assertEquals(10000L,tick("b",60000,false).single().ms)
        assertEquals(100L,tick("",60100).single().ms)
    }
    @Test fun periodRanksMemoryAndStreak(){
        val end=LocalDate.of(2026,3,6)
        fun row(day:LocalDate,id:String="a",ms:Long=1000)=Listening(id,day.toEpochDay(),21,ms)
        val rows=listOf(row(end),row(end.minusDays(1)),row(end.minusDays(3)),row(end.minusDays(4)),
            row(end.minusDays(5)),row(end.minusMonths(1)),row(end.minusMonths(1).plusDays(1)),
            row(end.minusYears(1)),row(end,"b",4000),row(end,"c",6000))
        val r=report(rows,listOf(song,song.copy(id="b"),song.copy(id="c",artist="Bia")),PeriodFilter.MONTH,end)
        assertEquals(15000L,r.total)
        assertEquals(1000L,r.prior)
        assertEquals(3,r.record)
        assertEquals(2,r.streak)
        assertEquals(song,r.memory)
        assertEquals("Ana",r.artists.first().name)
        assertEquals("c",r.tracks.first().song.id)
        assertEquals(2,r.albums.size)
        assertEquals(21,r.peak)
        assertEquals(r.total,r.days.sum())
        assertEquals(14000L,report(rows,listOf(song),PeriodFilter.WEEK,end).total)
        assertEquals(17000L,report(rows,listOf(song),PeriodFilter.YEAR,end).total)
        assertEquals(18000L,report(rows,listOf(song),PeriodFilter.ALL,end).total)
    }
}
