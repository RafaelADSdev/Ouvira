package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.io.File
import android.graphics.BitmapFactory
import androidx.palette.graphics.Palette
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.graphics.luminance
import androidx.media3.common.Player

@Composable fun MiniPlayer(vm:LibraryModel,s:Song,art:Modifier,backdrop:androidx.compose.ui.graphics.layer.GraphicsLayer){
    val foreground=if(base.luminance()>.5f) Color(0xff101014) else Color.White
    Box(Modifier.padding(horizontal=9.dp,vertical=playerGap).fillMaxWidth()
        .shadow(9.dp,CircleShape,ambientColor=Color.Black.copy(.28f),spotColor=Color.Black.copy(.36f))
        .clip(CircleShape).semantics {
            customActions=listOf(CustomAccessibilityAction("Anterior"){vm.controller?.seekToPrevious();true})
        }.clickable(onClickLabel="Abrir player") { vm.full=true }.pointerInput(vm){
            var move=Offset.Zero
            detectDragGestures(onDragStart={move=Offset.Zero},onDragEnd={
                if(-move.y>30.dp.toPx() && -move.y>kotlin.math.abs(move.x))vm.full=true
                else if(move.x>46.dp.toPx())vm.controller?.seekToPrevious()
                else if(move.x< -46.dp.toPx())vm.controller?.seekToNextMediaItem()
            }){_,delta->move+=delta}
        }){
        PlayerGlass(backdrop)
        Row(Modifier.fillMaxWidth().heightIn(min=56.dp).padding(start=18.dp,end=9.dp,top=4.dp,bottom=4.dp),
            verticalAlignment=Alignment.CenterVertically){
            Cover(s,art.size(36.dp),8)
            Column(Modifier.weight(1f).padding(start=10.dp,end=4.dp)) {
                Label(s.title,16,foreground,FontWeight.Bold)
                Label(s.artist,14,foreground.copy(alpha=.72f),FontWeight.Medium)
            }
            Action(if(vm.playing) I.Pause else I.PlayArrow,if(vm.playing)"Pausar" else "Reproduzir",foreground,36){vm.toggle()}
            Action(I.FastForward,"Próxima",foreground,34){vm.controller?.seekToNextMediaItem()}
        }
    }
}
@Composable private fun PlaybackProgress(vm:LibraryModel,s:Song){
    var position by remember(s.id){mutableLongStateOf(0L)}
    var length by remember(s.id,s.duration){mutableLongStateOf(s.duration)}
    var scrubbing by remember(s.id){mutableStateOf<Float?>(null)}
    LaunchedEffect(s.id,vm.controller,vm.playing){
        while(isActive){
            vm.controller?.let {
                position=it.currentPosition.coerceAtLeast(0)
                if(it.duration>0)length=it.duration
            }
            delay(if(vm.playing)250 else 800)
        }
    }
    val fraction=scrubbing ?: (position.toFloat()/maxOf(1L,length)).coerceIn(0f,1f)
    Column {
        Slider(value=fraction,onValueChange={scrubbing=it},enabled=length>0,
            onValueChangeFinished={vm.controller?.seekTo((fraction*length).toLong());scrubbing=null},
            modifier=Modifier.fillMaxWidth().semantics { contentDescription="Posição da música" })
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
            Label(millisText((fraction*length).toLong()),13,muted)
            Label(if(length>0) millisText(length) else "–:––",13,muted)
        }
    }
}
@Composable private fun PlayerActions(vm:LibraryModel){
    val tv = isTelevision()
    val playFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    if (tv && vm.full) LaunchedEffect(playFocus) { playFocus.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(vertical=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
        Action(I.Shuffle,"Aleatório",if(vm.shuffle)lilac else muted,22){vm.controller?.shuffleModeEnabled=!vm.shuffle}
        Action(I.SkipPrevious,"Anterior",size=36){vm.controller?.seekToPrevious()}
        Box(Modifier.size(if(LocalConfiguration.current.screenWidthDp<350)58.dp else 72.dp)
            .then(if (tv) Modifier.focusRequester(playFocus).onFocusChanged { focused = it.isFocused } else Modifier)
            .then(if (tv && focused) Modifier.border(4.dp, ink, CircleShape) else Modifier)
            .background(lilac,CircleShape).clip(CircleShape).clickable {vm.toggle()},contentAlignment=Alignment.Center){
            Icon(if(vm.playing)I.Pause else I.PlayArrow,if(vm.playing)"Pausar" else "Reproduzir",
                Modifier.size(38.dp),tint=MaterialTheme.colorScheme.onPrimary)
        }
        Action(I.SkipNext,"Próxima",size=36){vm.controller?.seekToNextMediaItem()}
        Action(if(vm.repeat==1) I.RepeatOne else I.Repeat,"Repetição",if(vm.repeat==0)muted else lilac,22){
            vm.controller?.repeatMode=when(vm.repeat){0->2;2->1;else->0}
        }
    }
}
@Composable private fun PlayerTools(vm:LibraryModel){
    HorizontalDivider(color=muted.copy(alpha=.2f))
    Row(Modifier.fillMaxWidth().padding(vertical=8.dp),horizontalArrangement=Arrangement.SpaceBetween){
        listOf(Triple(I.Lyrics,"Letra","lyrics"),Triple(I.Tune,"Equalizador","eq"),Triple(I.QueueMusic,"Fila","queue")).forEach{(icon,title,key)->
            Row(Modifier.heightIn(min=48.dp).clickable {vm.show(key)},verticalAlignment=Alignment.CenterVertically){
                Icon(icon,null,Modifier.size(20.dp),tint=muted)
                Label(title,13,muted,FontWeight.Bold,modifier=Modifier.padding(start=5.dp))
            }
        }
    }
}
@Composable fun PlayerScreen(vm:LibraryModel,s:Song,o:Options,art:Modifier) {
    val haptic=LocalHapticFeedback.current
    val accent=lilac
    val hint by produceState(accent,s.art,o.dynamic,accent) {
        value=if(s.art.isEmpty() || !o.dynamic) accent else withContext(Dispatchers.IO){
            val bitmap=BitmapFactory.decodeFile(s.art,BitmapFactory.Options().apply {inSampleSize=4})
            if(bitmap==null)accent else try{Color(Palette.from(bitmap).generate().getVibrantColor(accent.toArgb()))}
            finally{bitmap.recycle()}
        }
    }
    val tint by animateColorAsState(if(o.dynamic)lerp(base,hint,if(base.luminance()>.6f).20f else .32f) else base,tween(520),label="Cor da capa")
    val notice by vm.app.playback.notice.collectAsStateWithLifecycle()
    val timer by vm.app.playback.timer.collectAsStateWithLifecycle()
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint,base,base))).systemBarsPadding()
        .pointerInput(Unit){
            var dist=Offset.Zero
            detectDragGestures(onDragStart={dist=Offset.Zero},onDragEnd={
                if(dist.y>76.dp.toPx() && dist.y>kotlin.math.abs(dist.x))vm.full=false
                else if(dist.x>68.dp.toPx())vm.controller?.seekToPrevious()
                else if(dist.x< -68.dp.toPx())vm.controller?.seekToNextMediaItem()
            }){_,delta->dist+=delta}
        },contentAlignment=Alignment.TopCenter) {
        val size=minOf(maxWidth-66.dp,(maxHeight-398.dp).coerceAtLeast(155.dp),475.dp)
        Column(Modifier.widthIn(max=550.dp).fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight)
            .padding(horizontal=18.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.SpaceBetween){
            Row(Modifier.fillMaxWidth().heightIn(min=58.dp),verticalAlignment=Alignment.CenterVertically){
                Action(I.KeyboardArrowDown,"Recolher",size=30){vm.full=false}
                Label("Tocando agora",16,weight=FontWeight.Bold,modifier=Modifier.weight(1f),align=TextAlign.Center)
                Action(I.MoreVert,"Opções da música"){vm.panel=Panel("song",s.id)}
            }
            Cover(s,art.padding(vertical=10.dp).size(size),24)
            Column(Modifier.padding(horizontal=4.dp)){
                Row(Modifier.fillMaxWidth().padding(top=14.dp),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)){
                        Label(s.title,27,weight=FontWeight.ExtraBold,lines=2)
                        Label(s.artist,17,muted)
                    }
                    Action(if(s.favorite) I.Favorite else I.FavoriteBorder,if(s.favorite)"Remover das favoritas" else "Favoritar",
                        if(s.favorite)lilac else muted,28){
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        vm.task { vm.dao.like(s.id) }
                    }
                }
                if(notice.isNotEmpty())Label(notice,13,lilac,lines=2)
                if(timer>0)TextButton({vm.show("timer")}){Text("Temporizador ativo")}
                PlaybackProgress(vm,s)
                PlayerActions(vm)
            }
            PlayerTools(vm)
        }
    }
}
