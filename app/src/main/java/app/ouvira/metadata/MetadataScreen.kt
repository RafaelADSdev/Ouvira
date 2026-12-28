package app.ouvira

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.io.File

/**
 * Track data and covers for the Ouvira library only; audio files and their tags are not touched.
 * A protected profile needs the guardian, as in the track editor.
 */
@Composable internal fun MetadataScreen(vm:LibraryModel,songId:String?,onBack:()->Unit) {
    ParentArea(vm) {
        var picked by rememberSaveable(songId) { mutableStateOf(songId) }
        val choose=songId==null
        BackHandler(choose && picked!=null) { picked=null }
        val id=picked
        if(id==null) MetadataPicker(vm,onBack) { picked=it }
        else key(id) { MetadataTrack(vm,id) { if(choose) { picked=null } else { onBack() } } }
    }
}

@Composable private fun MetadataPicker(vm:LibraryModel,onBack:()->Unit,pick:(String)->Unit) {
    val library by vm.library.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    val results by produceState(emptyList<Song>(),library,query) {
        val catalog=library
        val text=query.folded()
        value=withContext(Dispatchers.Default) {
            catalog.songs.filter { !it.trashed && (text.isEmpty() || text in it.searchText) }
        }
    }
    Column {
        Top("Dados e capas",onBack)
        OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=20.dp),
            singleLine=true,label={Text("Buscar música, artista ou álbum")})
        if(results.isEmpty()) Label("Nenhuma faixa encontrada.",15,muted,modifier=Modifier.padding(20.dp))
        LazyColumn(contentPadding=PaddingValues(bottom=LocalPlayerInset.current+24.dp)) {
            items(results,key={it.id}) { song ->
                ItemRow(I.Edit,song.title,listOf(song.artist,song.album).filter { it.isNotBlank() }.joinToString(" • "),
                    tail={Cover(song,Modifier.size(48.dp))}) { pick(song.id) }
            }
        }
    }
}

@Composable private fun MetadataTrack(vm:LibraryModel,id:String,onBack:()->Unit) {
    val owner=remember(vm) { vm.app.profiles.active }
    val track by remember(vm,id) { vm.dao.observeTrack(id) }.collectAsStateWithLifecycle(null)
    val index by vm.library.collectAsStateWithLifecycle()
    val rules by FamilyGate.revision(vm.app).collectAsStateWithLifecycle()
    val protectedProfile=remember(rules,owner) { FamilyGate.isProtected(vm.app,owner.id) }
    val song=track?.takeIf { owner===vm.app.profiles.active && id in index.byId && vm.app.permits(it) }
    val online=remember { MetadataOnline() }
    Column {
        Top("Dados e capas",onBack)
        if(song==null) {
            Label("Faixa indisponível neste perfil.",modifier=Modifier.padding(20.dp))
            return@Column
        }
        key(song.revision) {
            var title by rememberSaveable(song.title) { mutableStateOf(song.title) }
            var artist by rememberSaveable(song.artist) { mutableStateOf(song.artist) }
            var album by rememberSaveable(song.album) { mutableStateOf(song.album) }
            var review by remember(song.title,song.artist,song.album,song.originalTitle) { mutableStateOf<Song?>(null) }
            var restore by remember(song.art,song.originalTitle) { mutableStateOf("") }
            var saving by remember { mutableStateOf(false) }
            val tags=LocalTags(title,artist,album)
            val changed=tags.trimmed()!=LocalTags(song.title,song.artist,song.album)
            val suggestion=remember(song.fileName) { suggestFromFileName(song.fileName) }
            val suggested=LocalTags(suggestion.title,suggestion.artist.ifEmpty { artist },
                suggestion.album.ifEmpty { album })
            fun save(expected:Song,value:LocalTags?) {
                if(saving) return
                saving=true
                vm.task {
                    try {
                        val ok=vm.app.changeTags(owner,expected,value)
                        vm.message(when {
                            !ok -> "A faixa mudou. Confira as informações e tente novamente."
                            value==null -> "Informações originais restauradas."
                            else -> "Alterações salvas neste perfil."
                        })
                    } finally { saving=false }
                }
            }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal=20.dp)
                .padding(bottom=LocalPlayerInset.current+28.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Cover(song,Modifier.size(96.dp))
                    Column(Modifier.weight(1f)) {
                        Label(song.title,17,weight=FontWeight.Bold,lines=2)
                        Label(song.fileName,13,muted,lines=2)
                        if(File(song.art).name.startsWith("custom-"))
                            TextButton({restore="cover"}) { Text("Restaurar capa") }
                    }
                }
                Label("As correções valem só neste perfil do Ouvira. O arquivo e as tags originais não mudam.",
                    14,muted,lines=3)
                if(suggested.valid && suggested.trimmed()!=tags.trimmed()) {
                    Label("Sugestão pelo nome do arquivo",16,weight=FontWeight.Bold)
                    Label(listOfNotNull("Título: ${suggestion.title}",
                        suggestion.artist.takeIf { it.isNotEmpty() }?.let { "Artista: $it" },
                        suggestion.album.takeIf { it.isNotEmpty() }?.let { "Álbum: $it" }).joinToString("\n"),
                        14,muted,lines=6)
                    OutlinedButton({ title=suggested.title;artist=suggested.artist;album=suggested.album }) {
                        Text("Preencher campos")
                    }
                }
                OutlinedTextField(title,{title=it},Modifier.fillMaxWidth(),label={Text("Título")},singleLine=true,
                    isError=title.isBlank() || title.length>200)
                OutlinedTextField(artist,{artist=it},Modifier.fillMaxWidth(),label={Text("Artista")},singleLine=true,
                    isError=artist.length>200)
                OutlinedTextField(album,{album=it},Modifier.fillMaxWidth(),label={Text("Álbum")},singleLine=true,
                    isError=album.length>200)
                if(!tags.valid) Label("Informe um título e use até 200 caracteres por campo, sem quebras de linha.",
                    14,muted,lines=3)
                Button({review=song},Modifier.fillMaxWidth(),enabled=tags.valid && changed && !saving) {
                    Text("Revisar alterações")
                }
                if(song.originalTitle!=null) TextButton({restore="tags"},Modifier.fillMaxWidth(),enabled=!saving) {
                    Text("Restaurar informações originais")
                }
                HorizontalDivider()
                if(protectedProfile) Label("Perfis protegidos não fazem consultas externas.",14,muted,lines=3)
                else MetadataSearch(
                    initial={ initialSearchTerms(title,artist,album,song.fileName) },
                    // Plain source names such as "manual" are ordinary words, not identifiers.
                    reserved=listOf(song.id,song.source.takeIf { ':' in it }.orEmpty(),song.remote,song.local,
                        song.fileName),
                    online=online,
                    allowed={ vm.app.metadataRow(owner,id,external=true)?.revision==song.revision },
                    use={ found -> title=found.title;artist=found.artist.ifEmpty { artist }
                        album=found.album.ifEmpty { album } },
                    cover={ image ->
                        val expected=song
                        vm.task {
                            val ok=vm.app.applyMetadataCover(owner,expected,image)
                            vm.message(if(ok) "Capa salva neste perfil." else "A faixa mudou. Confira a capa.")
                        }
                    })
            }
            review?.let { expected ->
                val value=tags.trimmed()
                AlertDialog(onDismissRequest={review=null},title={Text("Salvar estas informações?")},
                    text={Column(Modifier.verticalScroll(rememberScrollState())) {
                        listOf(Triple("Título",expected.title,value.title),
                            Triple("Artista",expected.artist,value.artist),
                            Triple("Álbum",expected.album,value.album)).filter { it.second!=it.third }.forEach {
                            Text("${it.first}: ${it.second.ifEmpty { "(vazio)" }} → ${it.third.ifEmpty { "(vazio)" }}")
                        }
                    }},
                    dismissButton={TextButton({review=null}) { Text("Cancelar") }},
                    confirmButton={TextButton({ review=null;save(expected,value) }) { Text("Salvar") }})
            }
            if(restore.isNotEmpty()) {
                val art=restore=="cover"
                AlertDialog(onDismissRequest={restore=""},
                    title={Text(if(art) "Restaurar capa?" else "Restaurar informações?")},
                    text={Text(if(art) "A capa voltará a ser automática. A imagem original será preservada."
                        else listOfNotNull(song.originalTitle,song.originalArtist,song.originalAlbum).joinToString("\n"))},
                    dismissButton={TextButton({restore=""}) { Text("Cancelar") }},
                    confirmButton={TextButton({
                        restore=""
                        if(art) vm.task {
                            val ok=owner===vm.app.profiles.active && owner.files.restoreCover(id,song.art)
                            vm.message(if(ok) "Capa automática restaurada." else "A capa mudou. Confira a faixa.")
                        } else save(song,null)
                    }) { Text("Restaurar") }})
            }
        }
    }
}

/**
 * Optional online lookup. Each request needs its own confirmation, which shows what is sent and
 * to whom. Leaving the screen cancels a pending request.
 */
@Composable internal fun MetadataSearch(initial:()->MetadataTerms,reserved:List<String>,online:MetadataOnline,
    allowed:suspend ()->Boolean,use:(MetadataTerms)->Unit,cover:(ByteArray)->Unit) {
    val scope=rememberCoroutineScope()
    var draft by remember { mutableStateOf<MetadataTerms?>(null) }
    var results by remember { mutableStateOf<List<MetadataCandidate>?>(null) }
    var release by remember { mutableStateOf<MetadataRelease?>(null) }
    var picture by remember { mutableStateOf<ByteArray?>(null) }
    var request by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    fun consult(block:suspend ()->Unit) {
        request?.cancel()
        error=""
        lateinit var job:Job
        job=scope.launch(start=CoroutineStart.LAZY) {
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(e:MetadataFailure) { error=e.message.orEmpty() }
            catch(_:Exception) { error="Não foi possível concluir a consulta." }
            finally { if(request===job) request=null }
        }
        request=job
        job.start()
    }
    Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Label("Busca opcional",16,weight=FontWeight.Bold)
        Label("Dados do MusicBrainz e capas do Cover Art Archive. Nada é enviado sem a sua confirmação.",
            14,muted,lines=3)
        if (draft == null) OutlinedButton({draft=initial()},enabled=request==null) { Text("Buscar no MusicBrainz") }
        if(request!=null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton({ request?.cancel();request=null }) { Text("Cancelar consulta") }
        }
        if(error.isNotEmpty()) Label(error,14,muted,lines=4)
        if (draft == null) results?.let { found ->
            if(found.isEmpty()) Label("Nenhum resultado. Ajuste os termos e busque novamente.",14,muted,lines=3)
            found.forEach { item ->
                HorizontalDivider()
                Label(item.title,16,weight=FontWeight.Bold,lines=2)
                Label(listOf(item.artist,"${item.score}% de correspondência")
                    .filter { it.isNotEmpty() }.joinToString(" • "),13,muted,lines=2)
                if(item.releases.isEmpty())
                    TextButton({use(MetadataTerms(item.title,item.artist))}) { Text("Usar nos campos") }
                item.releases.forEach { version ->
                    Label(listOf(version.title,version.date).filter { it.isNotEmpty() }.joinToString(" • "),14,lines=2)
                    Row {
                        TextButton({use(MetadataTerms(item.title,item.artist,version.title))}) {
                            Text("Usar nos campos")
                        }
                        TextButton({release=version},enabled=request==null) { Text("Buscar capa") }
                    }
                }
            }
        }
    }
    draft?.let { terms ->
        val problem=terms.problem(reserved)
        BackHandler { draft=null }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Enviar busca ao MusicBrainz?",fontWeight=FontWeight.Bold)
                Text("Somente os campos abaixo vão para musicbrainz.org, que também recebe seu endereço IP "+
                    "e a identificação do Ouvira. Campos vazios não são enviados.")
                OutlinedTextField(terms.title,{draft=terms.copy(title=it)},Modifier.fillMaxWidth(),
                    label={Text("Título procurado")},singleLine=true)
                OutlinedTextField(terms.artist,{draft=terms.copy(artist=it)},Modifier.fillMaxWidth(),
                    label={Text("Artista procurado")},singleLine=true)
                OutlinedTextField(terms.album,{draft=terms.copy(album=it)},Modifier.fillMaxWidth(),
                    label={Text("Álbum procurado")},singleLine=true)
                if(problem!=null) Text(problem,color=MaterialTheme.colorScheme.error)
                Button({
                    draft=null
                    results=null
                    consult { results=online.search(terms,allowed) }
                },Modifier.fillMaxWidth(),enabled=problem==null) { Text("Enviar busca") }
                TextButton({draft=null},Modifier.fillMaxWidth()) { Text("Cancelar") }
            }
        }
    }
    release?.let { version ->
        AlertDialog(onDismissRequest={release=null},title={Text("Buscar a capa?")},
            text={Text("O identificador público do lançamento “${version.title}” (${version.id}) será enviado a "+
                "coverartarchive.org. A imagem vem do Internet Archive (archive.org). Os dois serviços recebem "+
                "seu endereço IP.")},
            dismissButton={TextButton({release=null}) { Text("Cancelar") }},
            confirmButton={TextButton({
                release=null
                consult { picture=online.cover(version.id,allowed) }
            }) { Text("Baixar capa") }})
    }
    picture?.let { bytes ->
        val image=remember(bytes) { BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.asImageBitmap() }
        AlertDialog(onDismissRequest={picture=null},title={Text("Usar esta capa?")},
            text={
                if(image==null) Text("Não foi possível abrir a imagem.")
                else Image(image,"Capa encontrada",Modifier.fillMaxWidth().heightIn(max=320.dp))
            },
            dismissButton={TextButton({picture=null}) { Text("Cancelar") }},
            confirmButton={TextButton({ picture=null;cover(bytes) },enabled=image!=null) { Text("Usar capa") }})
    }
}
