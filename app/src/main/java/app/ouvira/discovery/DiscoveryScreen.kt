package app.ouvira

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable internal fun DiscoveryScreen(vm:LibraryModel) {
    val context=LocalContext.current
    val library by vm.library.collectAsStateWithLifecycle()
    val profile=vm.app.profiles.active.id
    val restricted=FamilyGate.isProtected(vm.app,profile)
    var query by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val active=vm.stack.lastOrNull()=="discover"
    var lists by remember(profile) { mutableStateOf<List<ImportedPlaylist>>(emptyList()) }
    var pending by remember(profile,library) { mutableStateOf<List<Unresolved>?>(null) }
    var linkText by remember { mutableStateOf("") }
    var linkDialog by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<MusicPage?>(null) }
    val incoming=vm.sharedMusicPage
    LaunchedEffect(incoming) {
        if(incoming!=null) {
            vm.sharedMusicPage=null
            if(!restricted)original=incoming
        }
    }
    LaunchedEffect(active,profile,library,revision) {
        if(!active || library===vm.app.loadingLibrary)return@LaunchedEffect
        error=false
        pending=null
        try {
            lists=if(restricted)emptyList() else withContext(Dispatchers.IO){ImportLibraryStore(vm.app).load(profile)}
            pending=withContext(Dispatchers.Default){unresolved(lists,library)}
        } catch(e:CancellationException){ throw e }
        catch(_:Exception) { error=true; lists=emptyList();pending=emptyList() }
    }
    val results by produceState<DiscoveryResults?>(null,library,query,lists,pending) {
        value=null
        if(query.isNotEmpty())delay(160)
        value=withContext(Dispatchers.Default){discover(query,library,lists,pending.orEmpty())}
    }
    val data=results
    val scroll=rememberLazyListState()
    LaunchedEffect(tab,query){scroll.scrollToItem(0)}
    Column(Modifier.fillMaxSize()){
        Top("Integrações e busca",vm::back)
        OutlinedTextField(query,{query=it.take(180)},singleLine=true,
            label={Text("Música, artista, álbum ou lista")},leadingIcon={Icon(I.Search,null)},
            trailingIcon={if(query.isNotEmpty())Action(I.Close,"Limpar busca"){query=""}},
            modifier=Modifier.fillMaxWidth().padding(horizontal=20.dp))
        LazyRow(contentPadding=PaddingValues(horizontal=20.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            val tabs=if(restricted)listOf("Músicas") else listOf("Músicas","Listas","Pendências")
            itemsIndexed(tabs) { i,title->
                val count=when(i){0->data?.songs?.size;1->data?.lists?.size;else->data?.pending?.size}
                FilterChip(tab==i,{tab=i},{Text(if(count==null || (i==2 && pending==null))title else "$title · $count")})
            }
        }
        if(data==null || pending==null || syncing)LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(state=scroll,contentPadding=PaddingValues(bottom=LocalPlayerInset.current+24.dp)) {
            if(!restricted)item {
                LazyRow(contentPadding=PaddingValues(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    item { Button({vm.go("imports")}){Text("Importar arquivo")} }
                    item { OutlinedButton({linkText="";linkDialog=true}){Text("Colar link")} }
                    item { OutlinedButton({vm.go("downloads")}){Text("Downloads")} }
                }
            }
            if(!restricted && tab==0)item {
                if(query.isBlank()) ItemRow(I.Mic,"Reconhecer música","Ouça um trecho e compare com faixas deste aparelho"){vm.go("recognize")}
                ItemRow(I.OpenInNew,"Buscar em outros serviços","Revise a busca antes de abrir o Spotify, YouTube Music e outros"){vm.musicServices(query)}
                if(query.isBlank()) ItemRow(I.Album,"Dados e capas","Revise título, artista, álbum e capa"){vm.lookupMetadata()}
            }
            if(error)item { Label("Não foi possível ler as listas deste perfil.",14,muted,modifier=Modifier.padding(20.dp)) }
            if(tab==2 || (data?.songs?.isEmpty()==true && tab==0))item {
                ItemRow(I.Sync,if(syncing)"Atualizando fontes…" else "Atualizar biblioteca",
                    "Confira as pastas conectadas e procure as faixas que faltam.") {
                    if(!syncing)scope.launch {
                        syncing=true
                        try { vm.app.files.sync();revision++ }
                        catch(e:CancellationException){throw e}
                        catch(_:Exception){vm.message("Confira as permissões das pastas e a conexão.")}
                        finally{syncing=false}
                    }
                }
                ItemRow(I.FolderOpen,"Gerenciar fontes","Celular, Drive e outras pastas"){vm.go("storage")}
            }
            if(data==null)return@LazyColumn
            when(tab){
                0->{
                    if(data.songs.isEmpty())item { DiscoveryHint("Nenhuma música disponível com esses critérios.") }
                    items(data.songs,key={it.id}) { song->
                        ItemRow(if(song.offline)I.OfflinePin else I.Cloud,song.title,
                            listOf(song.artist,song.album,if(song.offline)"Offline" else "Nuvem").filter(String::isNotBlank).joinToString(" · "),
                            tail={if(!song.offline && song.cloud && vm.app.permits(song,true))
                                Action(I.Download,"Baixar ${song.title}"){vm.trip(listOf(song))}}) {vm.play(listOf(song),0)}
                    }
                }
                1->{
                    if(data.lists.isEmpty())item { DiscoveryHint("Importe suas playlists do Spotify, YouTube Music, Música da Apple, M3U ou CSV. A busca usa os arquivos disponíveis neste perfil.") }
                    items(data.lists,key={it.id}) { list->
                        ItemRow(I.LibraryMusic,list.name,"${list.entries.size} itens"){vm.go("imports|${list.id}")}
                    }
                }
                2->{
                    if(data.pending.isEmpty() && pending!=null && !error)item { DiscoveryHint("Nenhuma pendência nesta busca.") }
                    items(data.pending,key={it.key}) { row->
                        ItemRow(I.Search,row.track.label,
                            "${row.playlist} · posição ${row.position+1} · ${row.hint}",
                            tail={ row.track.servicePage()?.let { page->
                                Action(I.OpenInNew,"Abrir no ${page.service}"){original=page}
                            } }){vm.go("imports|${row.key}")}
                    }
                }
            }
        }
    }
    if(linkDialog){
        val page=musicPage(linkText)
        val audio=audioLink(linkText)
        AlertDialog(onDismissRequest={linkDialog=false},title={Text("Abrir link")},
            text={Column {
                OutlinedTextField(linkText,{linkText=it.take(4096)},label={Text("Endereço HTTPS")},maxLines=3)
                Text(when{
                    page!=null->"Abrir no ${page.service}. Para trazer a lista, use o arquivo exportado."
                    audio!=null->"Arquivo de áudio. Confira a origem e o destino antes de baixar."
                    else->"Use um link do serviço musical ou um arquivo de áudio próprio ou autorizado."
                })
            }},dismissButton={TextButton({linkDialog=false}){Text("Cancelar")}},
            confirmButton={TextButton(enabled=page!=null || audio!=null,onClick={
                linkDialog=false
                if(page!=null)original=page
                else if(audio!=null){vm.linkDraft=audio.toString();vm.go("downloads")}
                linkText=""
            }){Text("Continuar")}})
    }
    original?.let { page->
        AlertDialog(onDismissRequest={original=null},title={Text(page.service)},
            text={Text("Este link abre ${Uri.parse(page.url).host}. Para localizar as músicas na sua biblioteca, escolha um arquivo de playlist exportado pelo serviço.")},
            dismissButton={TextButton({original=null;vm.go("imports")}){Text("Importar arquivo")}},
            confirmButton={TextButton({
                original=null
                runCatching {context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(page.url)))}
                    .onFailure {vm.message("Nenhum aplicativo disponível para abrir o link.")}
            }){Text("Abrir no serviço")}})
    }
}

@Composable private fun DiscoveryHint(text:String){
    Label(text,14,muted,modifier=Modifier.padding(20.dp),lines=5)
}
