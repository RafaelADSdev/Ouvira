package app.ouvira

import androidx.room.Entity
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

@Entity(tableName="listening", primaryKeys=["song","day","hour"])
data class Listening(val song:String,val day:Long,val hour:Int,val ms:Long)

// Measure elapsed playback, independent of media position, seeks and wall-clock changes.
internal data class ListeningSegment(val song:String,val since:Long) {
    fun rows(elapsed:Long,wall:Long,zone:ZoneId):List<Listening> {
        val delta=elapsed-since
        if(delta<=0) return emptyList()
        var start=wall-delta
        return buildList {
            while(start<wall) {
                val time=Instant.ofEpochMilli(start).atZone(zone)
                val next=minOf(wall,time.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
                    .plusHours(1).toInstant().toEpochMilli().coerceAtLeast(start+1))
                add(Listening(song,time.toLocalDate().toEpochDay(),time.hour,next-start))
                start=next
            }
        }
    }
}

class ListeningMeter {
    internal var active:ListeningSegment?=null
        private set
    fun update(id:String,elapsed:Long,wall:Long,zone:ZoneId,force:Boolean=true):List<Listening> {
        val previous=active
        if(!force && previous!=null && previous.song==id && elapsed-previous.since<10000) return emptyList()
        active=if(id.isBlank()) null else ListeningSegment(id,elapsed)
        return previous?.rows(elapsed,wall,zone).orEmpty()
    }
}

internal data class ListeningSnapshot(val saved:List<Listening>,val active:ListeningSegment?) {
    fun rows(elapsed:Long,wall:Long,zone:ZoneId):List<Listening> =
        if(active==null) saved else saved+active.rows(elapsed,wall,zone)
}

internal fun listeningTime(ms:Long)=if(ms<3600000) durationLabel(ms)
    else "${durationLabel(ms)} ${ms/1000%60} s"

enum class PeriodFilter(val label:String) { WEEK("Semana"), MONTH("Mês"), YEAR("Ano"), ALL("Tudo") }
val ptBR=Locale.forLanguageTag("pt-BR")
fun dayCount(count:Int)=if(count==1)"1 dia" else "$count dias"
fun streakLabel(count:Int)=if(count==1)"1 dia" else "$count dias seguidos"
fun LocalDate.monthLabel()=format(DateTimeFormatter.ofPattern("MMMM 'de' yyyy",ptBR))
fun durationLabel(ms:Long):String=when {
    ms>=3600000 -> "${ms/3600000} h ${ms/60000%60} min"
    ms>=60000 -> "${ms/60000} min ${ms/1000%60} s"
    ms in 1..999 -> "< 1 s"
    else -> "${ms/1000} s"
}
data class Rank(val name:String,val song:Song,val ms:Long)
data class Report(
    val total:Long,val prior:Long?,val hours:List<Long>,val days:List<Long>,
    val streak:Int,val record:Int,val artists:List<Rank>,val tracks:List<Rank>,
    val albums:List<Rank>,val memory:Song?,val activeDays:Int
) {
    val peak=hours.indices.maxBy { hours[it] }
    val clock="%02d:00".format(ptBR,peak)
    val phase=when(peak){in 0..5->"madrugada";in 6..11->"manhã";in 12..17->"tarde";else->"noite"}
    val personality get()=when {
        (tracks.firstOrNull()?.ms ?: 0)>total/3 -> "No repeat" to "Uma faixa ocupou mais de um terço do seu tempo."
        (artists.firstOrNull()?.ms ?: 0)>total/3 -> "Fã de carteirinha" to "Mais de um terço do tempo com o mesmo artista."
        record>=7 -> "Ritmo constante" to "Você ouviu música por pelo menos sete dias seguidos."
        else -> "Ouvido curioso" to "Você dividiu seu tempo entre diferentes sons."
    }
}

fun report(data:List<Listening>,songs:List<Song>,filter:PeriodFilter,end:LocalDate)=
    report(data,songs.associateBy { it.id },filter,end)

fun report(data:List<Listening>,catalog:Map<String,Song>,filter:PeriodFilter,end:LocalDate):Report {
    val start=when(filter){
        PeriodFilter.WEEK->end.minusDays(end.dayOfWeek.value-1L)
        PeriodFilter.MONTH->end.withDayOfMonth(1)
        PeriodFilter.YEAR->end.withDayOfYear(1)
        PeriodFilter.ALL->null
    }
    val previous=when(filter){
        PeriodFilter.WEEK->start!!.minusWeeks(1)
        PeriodFilter.MONTH->start!!.minusMonths(1)
        PeriodFilter.YEAR->start!!.minusYears(1)
        PeriodFilter.ALL->null
    }
    val first=start?.toEpochDay() ?: Long.MIN_VALUE
    val last=end.toEpochDay()
    val prior=previous?.let {
        val from=it.toEpochDay()
        val until=minOf(first,from+last-first+1)
        data.filter { row->row.day in from until until }.sumOf { row->row.ms }
    }
    val rows=data.filter { it.day in first..last }
    val hours=MutableList(24){0L}
    val days=MutableList(7){0L}
    val dates=sortedSetOf<Long>()
    val times=mutableMapOf<String,Long>()
    for(row in rows){
        hours[row.hour]+=row.ms
        days[LocalDate.ofEpochDay(row.day).dayOfWeek.value-1]+=row.ms
        dates.add(row.day)
        val id=catalog[row.song]?.id ?: row.song
        times[id]=(times[id] ?: 0)+row.ms
    }
    var run=0
    var best=0
    var prev=Long.MIN_VALUE
    for(day in dates){
        run=if(day==prev+1) run+1 else 1
        best=maxOf(best,run)
        prev=day
    }
    val tracks=times.mapNotNull { (id,time)->catalog[id]?.let { Rank(it.title,it,time) } }
        .sortedWith(compareByDescending<Rank>{it.ms}.thenBy { it.song.id })
    fun grouped(key:(Song)->Any,name:(Song)->String)=tracks.groupBy {key(it.song)}.values.map {
        val song=it.first().song
        Rank(name(song).ifBlank { "Sem identificação" },song,it.sumOf { r->r.ms })
    }.sortedByDescending { it.ms }
    val memory=data.filter { it.day==end.minusYears(1).toEpochDay() && it.song in catalog }
        .groupBy { catalog.getValue(it.song).id }.maxByOrNull { it.value.sumOf { row->row.ms } }?.key?.let { catalog[it] }
    return Report(hours.sum(),prior,hours,days,if(prev>=last-1)run else 0,best,
        grouped({it.artist},{it.artist}),tracks,grouped({it.artist to it.album},{it.album}),memory,dates.size)
}
