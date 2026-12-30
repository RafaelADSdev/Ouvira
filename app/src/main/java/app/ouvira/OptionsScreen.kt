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
import android.net.Uri
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.flow.first

@Composable fun Top(title:String,back:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=64.dp).padding(horizontal=4.dp),verticalAlignment=Alignment.CenterVertically){
        Action(I.ArrowBack,"Voltar",click=back)
        Label(title,24,weight=FontWeight.ExtraBold,modifier=Modifier.weight(1f))
    }
}
@Composable private fun Heading(name:String){
    Label(name,14,lilac,FontWeight.Bold,Modifier.padding(start=20.dp,top=20.dp,bottom=6.dp))
}
@Composable private fun Toggle(icon:ImageVector,title:String,note:String,checked:Boolean,click:()->Unit) {
    ItemRow(icon,title,note,tail={ Switch(checked,null) },click=click)
}
@Composable fun OptionsScreen(vm:LibraryModel,page:String,o:Options,rows:List<Song>){
    Column {
        Top(when(page){ "sources"->"Pastas e contas";"downloadSettings"->"Ajustes de downloads";"car"->"Android Auto";else->"Configurações" }){vm.back()}
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom=28.dp+LocalPlayerInset.current)) {
            when(page){
                "sources"->Sources(vm,o)
                "downloadSettings"->DownloadSettings(vm,o,rows)
                "car"->CarOptions(vm,o)
                else->Preferences(vm,o)
            }
        }
    }
}
@Composable private fun Preferences(vm:LibraryModel,o:Options){
    val app=vm.app
    ItemRow(I.FolderOpen,"Pastas e contas","Celular e Google Drive"){vm.go("sources")}
    ItemRow(I.DownloadForOffline,"Ajustes de downloads","Pastas, rede e fila do Drive"){vm.go("downloadSettings")}
    ItemRow(I.DirectionsCar,"Android Auto","Abas da biblioteca e acesso pelo carro"){vm.go("car")}
    Heading("Biblioteca")
    ItemRow(I.Palette,"Tema",o.skin.title){vm.show("theme")}
    Toggle(I.AutoAwesome,"Cores da capa","Colorir o fundo do player",o.dynamic){app.change {it.copy(dynamic=!it.dynamic)}}
    Toggle(I.Splitscreen,"Separar por origem","Mostrar os filtros Celular e Drive",o.separate){
        vm.source=if(o.separate)0 else 1
        vm.selection=null;app.change {it.copy(separate=!it.separate)}
    }
    ItemRow(I.Home,"Ao abrir o app",o.start.title){vm.show("start")}
    Toggle(I.Widgets,"Widget escuro","O tamanho se ajusta na tela inicial.",o.widgetDark){
        vm.task {app.change {it.copy(widgetDark=!it.widgetDark)}.join();OuviraWidget().updateAll(app)}
    }
    Heading("Reprodução")
    ItemRow(I.CloudOff,"Quando faltar sinal",ruleName(o.offline)){vm.show("offline")}
    ItemRow(I.Bedtime,"Temporizador"){vm.show("timer")}
    ItemRow(I.Speaker,"Áudio e filas","Volume uniforme e ajustes por saída"){vm.go("sound")}
    ItemRow(I.Tune,"Equalizador"){vm.show("eq")}
    var value by remember {mutableFloatStateOf(o.fade.toFloat())}
    Label("Transição entre faixas • "+if(value<1)"Desligada" else "${value.toInt()} s",16,weight=FontWeight.Bold,modifier=Modifier.padding(start=20.dp,top=16.dp))
    Slider(value,{value=it},Modifier.padding(horizontal=20.dp).semantics {contentDescription="Duração do crossfade"},
        valueRange=0f..12f,steps=11,onValueChangeFinished={app.change {it.copy(fade=value.toInt())}})
    Label("Ouvira  ${BuildConfig.VERSION_NAME}  •  Teste privado",12,muted,modifier=Modifier.padding(20.dp))
}
fun ruleName(s:OfflineRule)=listOf("Pular automaticamente","Pular e recuperar depois","Aguardar a conexão")[s.ordinal]
fun deletion(s:DeleteRule)=listOf("Manter no celular","Perguntar antes de excluir","Excluir a cópia automaticamente")[s.ordinal]

@Composable private fun SourceGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Label(title, 14, lilac, FontWeight.Bold, Modifier.padding(start = 4.dp, bottom = 8.dp).semantics { heading() })
        Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable private fun SourceRow(
    icon: ImageVector, title: String, note: String = "",
    tail: @Composable () -> Unit = { Icon(I.ChevronRight, null, tint = muted, modifier = Modifier.size(20.dp)) },
    click: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = click)
            .heightIn(min = 60.dp).padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(36.dp).background(lilac.copy(alpha = .12f), CircleShape), Alignment.Center) {
            Icon(icon, null, Modifier.size(21.dp), tint = lilac)
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 4.dp)) {
            Label(title, 15, weight = FontWeight.SemiBold, lines = 3)
            if (note.isNotEmpty()) Label(note, 13, muted, lines = 4)
        }
        tail()
    }
}

@Composable private fun SourceDivider() {
    HorizontalDivider(Modifier.padding(start = 62.dp, end = 16.dp), color = muted.copy(alpha = .14f))
}

@Composable private fun Sources(vm: LibraryModel, o: Options) {
    val actions = LocalActions.current
    val sources by vm.sources.collectAsStateWithLifecycle()
    val status by vm.app.files.status.collectAsStateWithLifecycle()
    SourceGroup("Celular e arquivos") {
        SourceRow(I.CreateNewFolder, "Adicionar pasta do celular", click = actions.tree)
        SourceDivider()
        SourceRow(I.AudioFile, "Selecionar arquivos", "Inclui o Drive pelo seletor do Android", click = actions.docs)
        if (sources.none { it.id == deviceMusic.id }) {
            SourceDivider()
            SourceRow(I.LibraryMusic, "Detectar músicas automaticamente", "Pasta Music do celular e subpastas", click = actions.music)
        }
    }
    SourceGroup("Google Drive") {
        if (o.driveAccount.isEmpty()) {
            SourceRow(I.CloudQueue, "Conectar conta Google", "Escolha uma pasta para sincronizar") { vm.show("driveInfo") }
        } else {
            SourceRow(I.CloudQueue, "Escolher pasta do Drive", o.driveAccount, tail = {
                Action(I.Logout, "Desconectar o Drive", muted, 21) { vm.show("disconnect") }
            }) { vm.browse() }
        }
    }
    SourceGroup("Na biblioteca") {
        if (sources.isEmpty() && status.isEmpty()) {
            Label("Adicione uma pasta ou selecione arquivos para começar.", 14, muted,
                modifier = Modifier.padding(16.dp), lines = 4)
        }
        sources.forEachIndexed { index, s ->
            if (index > 0) SourceDivider()
            val automatic = s.id == deviceMusic.id
            val needsAccess = automatic && !vm.app.canReadAudio()
            val icon = when {
                s.driveId.isNotEmpty() -> I.CloudQueue
                s.id == "manual" -> I.AudioFile
                automatic -> I.LibraryMusic
                else -> I.Folder
            }
            val note = when {
                needsAccess -> "Toque para permitir o acesso ao áudio"
                automatic -> "Detecção automática no celular"
                s.auto -> "Download automático"
                s.driveId.isNotEmpty() -> "Google Drive"
                s.id == "manual" -> ""
                else -> "Pasta do celular"
            }
            SourceRow(icon, s.name, note, tail = {
                Action(I.RemoveCircleOutline, "Remover ${s.name}", muted, 21) { vm.panel = Panel("remove", s.id) }
            }) {
                if (needsAccess) actions.music()
                else vm.task { vm.app.files.sync(s); vm.message("Biblioteca atualizada.") }
            }
        }
        if (status.isNotEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Label(status, 13, muted, modifier = Modifier.padding(16.dp), lines = 4)
        } else if (sources.isNotEmpty()) {
            HorizontalDivider(color = muted.copy(alpha = .14f))
            TextButton(onClick = {
                vm.task { vm.app.files.sync(); vm.message("Biblioteca atualizada.") }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(I.Sync, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Label("Atualizar agora", 14, lilac, FontWeight.Bold)
            }
        }
    }
}
@Composable fun DriveScreen(vm:LibraryModel){
    val path=vm.drivePath
    val actions=LocalActions.current
    fun up(){if(path.size==1)vm.back() else vm.browse(path.dropLast(1))}
    BackHandler {up()}
    Column {
        Top(path.last().second){up()}
        if(vm.folderAccount.isNotBlank()) Label(vm.folderAccount,13,muted,modifier=Modifier.padding(horizontal=20.dp))
        Label(path.joinToString("  /  "){it.second},13,muted,modifier=Modifier.padding(horizontal=20.dp,vertical=8.dp),lines=2)
        if(vm.driveLoading)LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f)) {
            if(vm.driveError.isNotBlank())item { ItemRow(I.Refresh,"Reconectar",vm.driveError,click=actions.connect) }
            if(!vm.driveLoading && vm.driveError.isEmpty() && vm.folders.isEmpty()) item {
                Label("Nenhuma subpasta",15,muted,modifier=Modifier.padding(20.dp))
            }
            items(vm.folders,key={it.id}){ dir->
                ItemRow(I.Folder,dir.name,tail={Icon(I.ChevronRight,null)}){vm.browse(path+(dir.id to dir.name))}
            }
        }
        Button(onClick={vm.chooseFolder()},enabled=path.size>1 && vm.folderAccount.isNotBlank() && vm.driveError.isEmpty() && !vm.driveLoading,
            modifier=Modifier.padding(bottom=LocalPlayerInset.current).padding(20.dp).fillMaxWidth().heightIn(min=52.dp)){Text("Usar esta pasta e suas subpastas")}
    }
}
@Composable private fun DownloadSettings(vm:LibraryModel,o:Options,rows:List<Song>){
    val app=vm.app
    val sources by vm.sources.collectAsStateWithLifecycle()
    val a=LocalActions.current
    val location=remember(o.target){o.target.takeIf {it.isNotEmpty()}?.let {Uri.parse(it).lastPathSegment?.substringAfter(':')} ?: "Escolher no celular"}
    if(!FamilyGate.isProtected(app,app.profiles.active.id)) {
        ItemRow(I.FolderOpen,"Pasta dos novos downloads",
            if(o.personalTarget.isBlank()) "Escolher no celular" else folderName(o.personalTarget),click=a.personalTarget)
        ItemRow(I.VideoLibrary,"Fila de vídeos", "Acompanhar downloads iniciados pela busca"){vm.go("videoDownload")}
    }
    ItemRow(I.FolderOpen,"Pasta das cópias do Drive",location,click=a.target)
    ItemRow(I.CloudDownload,"Cópias offline do Drive","Ver e gerenciar a fila"){vm.go("driveDownloads")}
    Toggle(I.Wifi,"Só em rede sem franquia","Aguardar Wi-Fi ou rede sem limite de dados",o.wifi){
        vm.task {
            val owner=app.profiles.active
            app.editOptions(owner.prefix) {it.copy(wifi=!o.wifi)}
            if(app.profiles.active===owner) {
                app.transfers(!o.wifi,true)
                app.restorePersonal(owner,replace=true)
            }
        }
    }
    Toggle(I.Headphones,"Ao escutar","Salvar músicas reproduzidas pelo Drive",o.onPlay){
        if(o.target.isBlank())a.target() else app.change {it.copy(onPlay=!it.onPlay)}
    }
    ItemRow(I.DeleteOutline,"Se for excluída do Drive",deletion(o.delete)){vm.show("deletion")}
    Heading("Download automático por pasta")
    val folders=sources.filter {it.driveId.isNotBlank()}
    if(folders.isEmpty()) ItemRow(I.Add,"Adicionar pasta do Drive"){vm.go("sources")}
    folders.forEach { s->
        Toggle(I.CloudDownload,s.name,"Incluir novas músicas",s.auto){
            if(o.target.isBlank())a.target() else vm.task {
                val changed=s.copy(auto=!s.auto)
                vm.dao.save(changed)
                if(changed.auto) { app.queue(rows.filter {it.source==s.id});app.files.sync(changed) }
            }
        }
    }
    ItemRow(I.Refresh,"Atualizar agora",highlight=true){vm.task {app.files.sync();vm.message("Biblioteca atualizada.")}}
    if(o.delete==DeleteRule.ASK)rows.filter {it.trashed && it.managed}.forEach { s->
        ItemRow(I.DeleteOutline,s.title,"Na lixeira do Drive. Revisar cópia local."){vm.panel=Panel("deleteCopy",s.id)}
    }
}

@Composable private fun CarOptions(vm:LibraryModel,o:Options){
    var help by remember { mutableStateOf(false) }
    ItemRow(I.DirectionsCar,"Como abrir no carro","Na grade de apps da central, toque em Ouvira. Se o ícone não aparecer, veja a ajuda.",
        tail={ Action(if(help) I.ExpandLess else I.ExpandMore,if(help) "Fechar ajuda" else "Ouvira não aparece?"){ help=!help } }
    ){ help=!help }
    AnimatedVisibility(help) {
        Column(Modifier.padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Label("Ouvira não aparece?",16,weight=FontWeight.Bold)
            Label("Com o carro parado, abra as configurações do Android Auto no celular. Em Personalizar inicializador, marque Ouvira e reconecte o celular.",14,muted,lines=Int.MAX_VALUE)
            Label("Se instalou o APK e o Ouvira não está na lista, abra Versão. Toque 10 vezes nas informações da versão e confirme. No menu ⋮, abra Configurações do desenvolvedor e ative Fontes desconhecidas.",14,muted,lines=Int.MAX_VALUE)
            Label("Essa opção também permite outros apps compatíveis instalados fora da Play Store. Ative só se confiar neles.",14,muted,lines=Int.MAX_VALUE)
        }
    }
    Heading("Abas da central")
    Label("Escolha até quatro. Toque em uma aba marcada para removê-la. Para abrir as faixas direto, adicione Músicas e mova para o início.",14,muted,
        modifier=Modifier.padding(horizontal=20.dp,vertical=4.dp),lines=5)
    (o.car+Shortcut.entries.filterNot {it in o.car}).forEach { sc->
        val index=o.car.indexOf(sc)
        ItemRow(if(index<0)I.AddCircleOutline else I.CheckCircle,sc.label,highlight=index>=0,
            tail={ if(index>0)Action(I.ArrowUpward,"Mover ${sc.label} para cima"){
                vm.app.change {it.copy(car=it.car.toMutableList().apply {add(index-1,removeAt(index))})}
            }}){
            when {
                index<0 && o.car.size>=4->vm.message("Remova um atalho antes de adicionar outro.")
                index<0->vm.app.change {it.copy(car=it.car+sc)}
                o.car.size>1->vm.app.change {it.copy(car=it.car-sc)}
                else->vm.message("Escolha pelo menos um atalho.")
            }
        }
    }
}
