package app.ouvira

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.*

private val clockFormat=DateTimeFormatter.ofPattern("HH:mm",ptBR)

@Composable private fun Dial(r:Report,now:LocalTime?) {
    val accent=lilac
    val faint=muted.copy(alpha=.2f)
    Box(Modifier.widthIn(max=310.dp).fillMaxWidth().aspectRatio(1f),contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize().padding(25.dp).semantics {
            contentDescription=r.hours.mapIndexedNotNull { h,v->if(v>0)"$h horas, ${durationLabel(v)}" else null }.joinToString()
        }){
            val radius=size.minDimension/2
            val max=r.hours.max().coerceAtLeast(1)
            drawCircle(faint,radius,style=androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            r.hours.forEachIndexed { h,ms->
                val angle=h*PI/12-PI/2
                fun point(f:Float)=center+Offset(cos(angle).toFloat(),sin(angle).toFloat())*(radius*f)
                val level=ms.toFloat()/max
                val end=point(.54f+.36f*level)
                if(h==r.peak && ms>0)drawLine(accent.copy(alpha=.18f),point(.49f),end,radius*.14f,StrokeCap.Round)
                drawLine(if(ms==0L)faint else accent.copy(alpha=.42f+.58f*level),
                    point(.49f),end,radius*.078f,StrokeCap.Round)
            }
            if(now!=null){
                val angle=now.toSecondOfDay()*PI/43200-PI/2
                val position=center+Offset(cos(angle).toFloat(),sin(angle).toFloat())*radius
                drawCircle(accent,4.dp.toPx(),position)
            }
        }
        listOf(Alignment.TopCenter,Alignment.CenterEnd,Alignment.BottomCenter,Alignment.CenterStart)
            .forEachIndexed { i,a->Label("${i*6}",13,muted,FontWeight.Bold,Modifier.align(a)) }
        Column(horizontalAlignment=Alignment.CenterHorizontally){
            Label(now?.format(clockFormat) ?: r.clock,24,ink,FontWeight.ExtraBold)
            Label(if(now!=null)"agora" else "pico",12,muted)
        }
    }
}

@Composable private fun WeekBars(r:Report) {
    val max=r.days.max().coerceAtLeast(1)
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
        r.days.forEachIndexed { i,ms->
            Column(Modifier.weight(1f).semantics(mergeDescendants=true){
                contentDescription=durationLabel(ms)
            },horizontalAlignment=Alignment.CenterHorizontally){
                Box(Modifier.size(17.dp,82.dp).background(muted.copy(alpha=.12f),CircleShape)){
                    if(ms>0)Box(Modifier.fillMaxWidth().fillMaxHeight((ms.toFloat()/max).coerceAtLeast(.05f))
                        .align(Alignment.BottomCenter).background(lilac,CircleShape))
                }
                Label(listOf("Seg","Ter","Qua","Qui","Sex","Sáb","Dom")[i],12,muted,modifier=Modifier.padding(top=6.dp))
            }
        }
    }
}

@Composable private fun StatBox(title:String,content:@Composable ColumnScope.()->Unit){
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer,RoundedCornerShape(26.dp))
        .padding(18.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
        Label(title,18,ink,FontWeight.ExtraBold)
        content()
    }
}

@Composable fun ListeningScreen(vm:LibraryModel,songs:Map<String,Song>,dynamic:Boolean){
    val profile=vm.app.profiles.active
    val privacy=profile.privacy
    val history by remember(privacy){privacy.snapshots()}.collectAsStateWithLifecycle(null)
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var filter by rememberSaveable { mutableStateOf(PeriodFilter.MONTH) }
    var offset by rememberSaveable { mutableLongStateOf(0) }
    var category by rememberSaveable { mutableIntStateOf(0) }
    var replay by remember { mutableStateOf<Report?>(null) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(lifecycle){
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
            while(isActive){ today=LocalDate.now();delay(60000) }
        }
    }
    val end=when(filter){
        PeriodFilter.MONTH->today.withDayOfMonth(1).plusMonths(1-offset).minusDays(1)
        PeriodFilter.YEAR->today.withDayOfYear(1).plusYears(1-offset).minusDays(1)
        PeriodFilter.WEEK->today.plusDays(7L-today.dayOfWeek.value).minusWeeks(offset)
        PeriodFilter.ALL->today
    }.coerceAtMost(today)
    val title=when(filter){
        PeriodFilter.MONTH->end.monthLabel()
        PeriodFilter.YEAR->end.year.toString()
        PeriodFilter.ALL->"Todo o período"
        PeriodFilter.WEEK->{
            val fmt=java.time.format.DateTimeFormatter.ofPattern("dd/MM/yy")
            end.minusDays(end.dayOfWeek.value-1L).format(fmt)+" – "+end.format(fmt)
        }
    }
    var measuring by remember(privacy){ mutableStateOf(privacy.enabled) }
    var confirmClear by remember { mutableStateOf(false) }
    if(confirmClear)AlertDialog(onDismissRequest={confirmClear=false},
        title={Text("Apagar tempos de escuta?")},
        text={Text("Remove os tempos deste perfil no aparelho e recalcula o Replay. Favoritos, contadores de reprodução, histórico recente e músicas serão mantidos.")},
        dismissButton={TextButton({confirmClear=false}){Text("Cancelar")}},
        confirmButton={TextButton({
            confirmClear=false
            vm.task { privacy.clear(); vm.message("Tempos de escuta apagados.") }
        }){Text("Apagar")}})
    val data=history
    var result by remember(privacy,filter,end){mutableStateOf<Report?>(null)}
    var now by remember(privacy,filter,end){mutableStateOf<LocalTime?>(null)}
    val currentPeriod=end==today
    LaunchedEffect(data,songs,filter,end,currentPeriod,lifecycle){
        if(data==null)return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
            val visible=withContext(Dispatchers.Default){
                if(!FamilyGate.isProtected(vm.app,profile.id))data else ListeningSnapshot(data.saved.filter { it.song in songs },
                    data.active?.takeIf { it.song in songs })
            }
            val live=currentPeriod && visible.active!=null
            while(isActive){
                val elapsed=android.os.SystemClock.elapsedRealtime()
                val wall=System.currentTimeMillis()
                val zone=ZoneId.systemDefault()
                val local=Instant.ofEpochMilli(wall).atZone(zone)
                if(local.toLocalDate()!=today){ today=local.toLocalDate();break }
                val next=withContext(Dispatchers.Default){
                    report(visible.rows(elapsed,wall,zone),songs,filter,end)
                }
                result=next
                now=if(live)local.toLocalTime() else null
                if(!live)break
                // Align the next frame to the counter, without accumulating rendering delays.
                val due=elapsed+1000-next.total%1000
                delay((due-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(50))
            }
        }
    }
    val r=result
    Column(Modifier.fillMaxSize()){
        Top("Minha escuta"){vm.back()}
        LazyRow(contentPadding=PaddingValues(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(7.dp)){
            items(PeriodFilter.entries.toList()){ p->
                FilterChip(filter==p,{filter=p;offset=0},{Text(p.label)})
            }
        }
        if(filter!=PeriodFilter.ALL)Row(Modifier.fillMaxWidth().padding(horizontal=10.dp),
            verticalAlignment=Alignment.CenterVertically){
            Action(I.ChevronLeft,"Período anterior"){offset++}
            Label(title,16,ink,FontWeight.Bold,Modifier.weight(1f),align=TextAlign.Center)
            IconButton({offset--},enabled=offset>0){Icon(I.ChevronRight,"Próximo período")}
        }
        if(r==null){LinearProgressIndicator(Modifier.fillMaxWidth());return@Column}
        key(filter,end){
            LazyColumn(contentPadding=PaddingValues(16.dp,16.dp,16.dp,16.dp+LocalPlayerInset.current),verticalArrangement=Arrangement.spacedBy(14.dp)){
                fun LazyListScope.privacyControls()=item {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Label("Medir tempo de escuta",14,ink,modifier=Modifier.weight(1f))
                        Switch(measuring,{ enabled->vm.task {
                            privacy.enable(enabled)
                            measuring=privacy.enabled
                        } })
                        TextButton({confirmClear=true},enabled=data!=null && (data.saved.isNotEmpty() || data.active!=null)){Text("Apagar")}
                    }
                    if(!measuring) Label("Medição pausada. Os tempos já salvos permanecem disponíveis.",13,muted,lines=3)
                }
                if(r.memory!=null && offset==0L)item {
                    ItemRow(I.History,"Há um ano, neste dia","${r.memory.title} · ${r.memory.artist}",true){
                        vm.play(listOf(r.memory),0)
                    }
                }
                if(r.total==0L){
                    privacyControls()
                    item { StatBox("Ainda sem escutas"){
                        Label("O tempo começa a contar quando a música toca. As escutas anteriores à atualização não têm duração registrada.",15,muted,lines=6)
                    }}
                    return@LazyColumn
                }
                item { StatBox("Relógio de escuta"){
                    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){Dial(r,now)}
                    if(now!=null)Label("Pico de escuta · ${r.clock} (${r.phase})",13,muted,lines=2)
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        listOf("Tempo ouvido" to listeningTime(r.total),"Sequência" to dayCount(r.streak)).forEach { (name,value)->
                            Column(Modifier.weight(1f).background(MaterialTheme.colorScheme.secondaryContainer,RoundedCornerShape(18.dp)).padding(12.dp)){
                                Label(name,12,muted)
                                Label(value,18,lilac,FontWeight.ExtraBold,lines=3)
                            }
                        }
                    }
                    Label("Recorde no período · ${dayCount(r.record)}",14,muted)
                    r.prior?.let { prior->
                        val change=if(prior>0) "%+.1f%%".format(ptBR,(r.total-prior)*100.0/prior) else "Sem registros"
                        Label("$change · período anterior (${durationLabel(prior)})",13,muted,lines=2)
                    }
                }}
                if(filter==PeriodFilter.MONTH || filter==PeriodFilter.YEAR)item {
                    Column(Modifier.background(MaterialTheme.colorScheme.secondaryContainer,RoundedCornerShape(22.dp))){
                        ItemRow(I.AutoAwesome,"Ouvira Replay","Ver retrospectiva de $title",true,
                            tail={Icon(I.PlayCircle,null,tint=lilac)}){replay=r}
                        if(filter==PeriodFilter.YEAR && r.tracks.isNotEmpty()){
                            ItemRow(I.QueueMusic,"Top 100 de $title","Tocar as ${minOf(100,r.tracks.size)} mais ouvidas"){
                                vm.play(r.tracks.take(100).map {it.song},0)
                            }
                        }
                    }
                }
                item {
                    val online=vm.app.online()
                    val suggestionState=produceState<ListeningInsight?>(null,r,songs,online){
                        value=withContext(Dispatchers.Default){listeningInsight(r,songs.values,online)}
                    }
                    val insight=suggestionState.value
                    if(insight!=null)StatBox("Seu ritmo"){
                        Label(insight.summary,14,muted,lines=5)
                        insight.song?.let { suggestion->
                            ItemRow(I.PlayCircle,suggestion.title,insight.reason,true){vm.play(listOf(suggestion),0)}
                        }
                    }
                }
                privacyControls()
                item { StatBox("Atividade por dia"){WeekBars(r)} }
                item {
                    LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        itemsIndexed(listOf("Artistas","Músicas","Álbuns")){i,name->
                            FilterChip(category==i,{category=i},{Text(name)})
                        }
                    }
                }
                val ranks=listOf(r.artists,r.tracks,r.albums)[category]
                itemsIndexed(ranks.take(100)){i,rank->
                    Row(Modifier.fillMaxWidth().clickable {
                        val queue=r.tracks.map {it.song}.filter { s->when(category){
                            0->s.artist==rank.song.artist
                            2->s.album==rank.song.album && s.artist==rank.song.artist
                            else->true
                        }}
                        vm.play(queue,if(category==1)i else 0)
                    }.padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        Label("${i+1}",13,muted)
                        Cover(rank.song,Modifier.size(48.dp),if(category==0)24 else 10)
                        Column(Modifier.weight(1f)){
                            Label(rank.name,15,ink,FontWeight.Bold)
                            if(category!=0)Label(rank.song.artist,12,muted)
                        }
                        Label(durationLabel(rank.ms),12,lilac)
                    }
                }
                item { Label("Tempos medidos neste dispositivo. O ranking inclui as faixas disponíveis na biblioteca.",12,muted,lines=4) }
            }
        }
    }
    replay?.let { Replay(vm,it,title,filter==PeriodFilter.YEAR,dynamic){replay=null} }
}
