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
import kotlinx.coroutines.*
import java.time.LocalDate
import android.graphics.BitmapFactory
import android.animation.ValueAnimator
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.palette.graphics.Palette

private data class Slide(val heading:String,val main:String,val note:String,val song:Song?)

@Composable fun Replay(vm:LibraryModel,r:Report,title:String,annual:Boolean,dynamic:Boolean,close:()->Unit){
    val track=r.tracks.firstOrNull()
    val artist=r.artists.firstOrNull()
    val album=r.albums.firstOrNull()
    val span=if(annual)"ano" else "mês"
    val slides=remember(r,title){
        val fallback="Fora da biblioteca"
        listOf(
            Slide("Ouvira Replay","Seu $span em música",title,track?.song),
            Slide("Tempo de escuta",durationLabel(r.total),"Em ${dayCount(r.activeDays)} de música",r.tracks.getOrNull(1)?.song),
            Slide("Seu artista do $span",artist?.name ?: fallback,artist?.let { durationLabel(it.ms) }.orEmpty(),artist?.song),
            Slide("No repeat",track?.name ?: fallback,track?.let {"${it.song.artist}  ·  ${durationLabel(it.ms)}"}.orEmpty(),track?.song),
            Slide("Álbum favorito",album?.name ?: fallback,album?.let {"${it.song.artist}  ·  ${durationLabel(it.ms)}"}.orEmpty(),album?.song),
            Slide("Seu horário musical",r.clock,"Sua hora de pico fica na ${r.phase}.",r.tracks.getOrNull(2)?.song),
            Slide("Sua maior sequência",dayCount(r.record),"Seu recorde em $title",r.tracks.getOrNull(3)?.song),
            Slide("Sua personalidade musical",r.personality.first,r.personality.second,r.tracks.getOrNull(4)?.song),
            Slide("Seu Replay",title,durationLabel(r.total),track?.song)
        )
    }
    var index by rememberSaveable { mutableIntStateOf(0) }
    val slide=slides[index]
    val song=slide.song ?: track?.song
    val last=index==slides.lastIndex
    var paused by remember { mutableStateOf(!ValueAnimator.areAnimatorsEnabled()) }
    var audible by remember {mutableStateOf(false)}
    var progress by remember(index){mutableFloatStateOf(0f)}
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val running=!paused && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val playback=vm.app.playback
    DisposableEffect(index,running,audible){
        if(running && audible && song!=null) playback.excerpt.value=Excerpt(song)
        onDispose { playback.excerpt.value=null }
    }
    LaunchedEffect(index,running){
        if(running && !last){
            while(progress<1f){delay(80);progress+=.01f}
            index++
        }
    }
    val accent by produceState(Color(0xff8051d9),song?.art,dynamic){
        value=withContext(Dispatchers.IO){
            val cover=if(dynamic && !song?.art.isNullOrBlank())BitmapFactory.decodeFile(song?.art,
                BitmapFactory.Options().apply {inSampleSize=4}) else null
            val fallback=0xff8051d9.toInt()
            if(cover==null)Color(fallback) else try {
                val p=Palette.from(cover).generate()
                Color(p.getVibrantColor(p.getDominantColor(fallback)))
            } finally {cover.recycle()}
        }
    }
    val tint by animateColorAsState(lerp(Color(0xff131126),accent,.42f),tween(350),label="Capa")
    Dialog(close,DialogProperties(usePlatformDefaultWidth=false)){
        Column(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xff100e20),tint)))
            .systemBarsPadding().padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally){
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){
                slides.indices.forEach { i->
                    Box(Modifier.weight(1f).height(4.dp).background(Color.White.copy(.24f),CircleShape)){
                        if(i<=index)Box(Modifier.fillMaxHeight().fillMaxWidth(if(i==index && !last)progress else 1f)
                            .background(Color.White,CircleShape))
                    }
                }
            }
            Row(verticalAlignment=Alignment.CenterVertically){
                Label("REPLAY  /  $title",13,Color.White,FontWeight.Bold,Modifier.weight(1f))
                if(song!=null)Action(if(audible)I.VolumeUp else I.VolumeOff,
                    if(audible)"Silenciar" else "Ouvir trechos e pausar o player",Color.White){
                    audible=!audible
                    if(audible)paused=false
                }
                Action(I.Close,"Fechar Replay",Color.White,click=close)
            }
            AnimatedContent(index,Modifier.weight(1f).fillMaxWidth(),transitionSpec={
                (fadeIn(tween(260))+slideInVertically(tween(260)){it/18}) togetherWith fadeOut(tween(150))
            },label="História"){ page->
                val s=slides[page]
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=8.dp),
                    verticalArrangement=Arrangement.spacedBy(14.dp,Alignment.CenterVertically),
                    horizontalAlignment=Alignment.CenterHorizontally){
                    Label(s.heading,22,Color.White,FontWeight.Bold,lines=2,align=TextAlign.Center)
                    val cover=s.song ?: track?.song
                    if(cover!=null)Cover(cover,Modifier.size(if(page==2 || page==8)124.dp else 184.dp),if(page==4)18 else 100)
                    Label(s.main,34,Color.White,FontWeight.ExtraBold,lines=3,align=TextAlign.Center)
                    Label(s.note,16,Color.White,FontWeight.SemiBold,lines=3,align=TextAlign.Center)
                    if(page==2)r.artists.take(5).drop(1).forEachIndexed { i,a->
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            Label("${i+2}",16,Color.White)
                            Cover(a.song,Modifier.size(36.dp),18)
                            Label(a.name,15,Color.White,FontWeight.Bold,Modifier.weight(1f))
                            Label(durationLabel(a.ms),12,Color.White)
                        }
                    }
                    if(page==8){
                        listOf("Artista" to artist?.name,"Música" to track?.name,"Álbum" to album?.name,
                            "Pico" to r.clock,"Sequência" to dayCount(r.record)).forEach { (name,value)->
                            if(value!=null)Label("$name  ·  $value",16,Color.White,lines=2,align=TextAlign.Center)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
                Action(I.ChevronLeft,"Anterior",Color.White,30){if(index>0)index-- else progress=0f}
                if(last)Button({paused=true;vm.task {shareReplay(vm.app,r,title,tint.toArgb())}}){Text("Compartilhar")}
                else Action(if(paused)I.PlayArrow else I.Pause,if(paused)"Continuar" else "Pausar",Color.White,30){paused=!paused}
                Action(if(last)I.Replay else I.ChevronRight,if(last)"Rever" else "Próximo",Color.White,30){
                    index=if(last)0 else index+1
                }
            }
        }
    }
}
