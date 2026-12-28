package app.ouvira

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable internal fun isTelevision()=
    (LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK)==Configuration.UI_MODE_TYPE_TELEVISION

@Composable private fun TvRow(title:String,subtitle:String,selected:Boolean,onClick:()->Unit) {
    var focused by remember { mutableStateOf(false) }
    val background=when {
        focused -> lilac
        selected -> MaterialTheme.colorScheme.secondaryContainer
        else -> Color.Transparent
    }
    Row(Modifier.fillMaxWidth().background(background,RoundedCornerShape(12.dp))
        .onFocusChanged { focused=it.isFocused }.clickable(onClick=onClick)
        .padding(horizontal=16.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
        val fg=if(focused)MaterialTheme.colorScheme.onPrimary else ink
        Column(Modifier.weight(1f)) {
            Label(title,17,fg,FontWeight.Bold)
            Label(subtitle,13,if(focused)fg else muted)
        }
        if(selected)Icon(I.GraphicEq,"Em reprodução",tint=fg)
    }
}

@Composable internal fun TelevisionLibrary(vm:LibraryModel,rows:List<Song>) {
    val actions=LocalActions.current
    val focus=remember {FocusRequester()}
    var query by remember {mutableStateOf("")}
    val items=remember(rows,query) {
        val term=query.folded()
        if(term.isBlank())rows else rows.filter {term in it.searchText}
    }
    val current=rows.find {vm.isCurrent(it.id)}
    val profile=vm.app.profiles
    Row(Modifier.fillMaxSize().padding(horizontal=34.dp).padding(top=20.dp,bottom=LocalPlayerInset.current+12.dp),
        horizontalArrangement=Arrangement.spacedBy(32.dp)){
        Column(Modifier.weight(.36f).fillMaxHeight(),horizontalAlignment=Alignment.CenterHorizontally) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Mark(32)
                Label("Ouvira",26,weight=FontWeight.ExtraBold,modifier=Modifier.padding(start=8.dp))
            }
            Box(Modifier.weight(1f).padding(12.dp),contentAlignment=Alignment.Center) {
                if(current!=null) Cover(current,Modifier.aspectRatio(1f),20) else Mark(96)
            }
            Label(current?.title ?: "Sua biblioteca",20,weight=FontWeight.Bold)
            Label(current?.artist ?: profile.list()[profile.active.id].orEmpty(),14,muted)
            if(current!=null) Row {
                Action(I.SkipPrevious,"Anterior"){vm.controller?.seekToPrevious()}
                Action(if(vm.playing)I.Pause else I.PlayArrow,if(vm.playing)"Pausar" else "Reproduzir",lilac,32){vm.toggle()}
                Action(I.SkipNext,"Próxima"){vm.controller?.seekToNextMediaItem()}
            }
            Row {
                TextButton(onClick={vm.go("profiles")},modifier=Modifier.focusRequester(focus)){Text("Perfis")}
                TextButton(onClick={vm.go("sessions")}){Text("Sessões")}
                TextButton(onClick={vm.go("connect")}){Text("Connect")}
            }
        }
        Column(Modifier.weight(.64f)) {
            OutlinedTextField(query,{query=it},singleLine=true,placeholder={Text("Buscar na biblioteca")},
                leadingIcon={Icon(I.Search,null)},modifier=Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            if(rows.isEmpty()){
                Label("Adicione músicas a esta TV",21,weight=FontWeight.Bold,modifier=Modifier.padding(vertical=12.dp))
                Label("Escolha arquivos acessíveis neste aparelho para ouvir sem depender do celular.",
                    15,muted,lines=3)
                Button(onClick=actions.docs,modifier=Modifier.padding(top=16.dp)){Text("Escolher músicas")}
                OutlinedButton(onClick={vm.go("sources")}){Text("Pastas e contas")}
            } else if(items.isEmpty())Label("Nenhuma música encontrada.",16,muted)
            else LazyColumn(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                itemsIndexed(items,key={_,song->song.id}) { index,song->
                    TvRow(song.title,song.artist,vm.isCurrent(song.id)){vm.play(items,index)}
                }
            }
        }
    }
    LaunchedEffect(Unit){ focus.requestFocus() }
}
