package app.ouvira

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable internal fun LibraryCenter(vm:LibraryModel) {
    val library by vm.library.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var editedOnly by rememberSaveable { mutableStateOf(false) }
    val results by produceState(emptyList<Song>(),library,query,editedOnly) {
        val catalog=library
        val text=query.folded().trim()
        val only=editedOnly
        value=withContext(Dispatchers.Default) {
            catalog.songs.filter { !it.trashed && (!only || it.originalTitle!=null) &&
                (text.isEmpty() || text in it.searchText || text in it.originalTitle.orEmpty().folded()) }
        }
    }
    Column {
        Top("Gerenciar biblioteca",vm::back)
        LazyColumn(contentPadding=PaddingValues(bottom=LocalPlayerInset.current+24.dp)) {
            item {
                ItemRow(I.ImportExport,"Backup e restauração","Leve playlists, sessões, favoritas e edições para outro aparelho"){
                    vm.go("libraryBackup")
                }
                if(!FamilyGate.isProtected(vm.app,vm.app.profiles.active.id))
                    ItemRow(I.Album,"Dados e capas","Conferir sugestões de título, artista e álbum"){vm.lookupMetadata()}
                ItemRow(I.ContentCopy,"Revisar duplicatas","Compare as cópias sem apagar arquivos"){
                    vm.go("duplicates")
                }
                HorizontalDivider(Modifier.padding(horizontal=20.dp))
                Label("Informações e capas",19,weight=FontWeight.Bold,modifier=Modifier.padding(20.dp))
                OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=20.dp),
                    singleLine=true,label={Text("Buscar música, artista ou álbum")})
                Row(Modifier.padding(horizontal=20.dp, vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    FilterChip(editedOnly,{editedOnly=!editedOnly},label={Text("Só editadas")})
                    Spacer(Modifier.width(14.dp))
                    Label(numberSongs(results.size),13,muted)
                }
                if(results.isEmpty()) Label(if(editedOnly) "Nenhuma edição encontrada." else "Nenhuma faixa encontrada.",
                    15,muted,modifier=Modifier.padding(20.dp))
            }
            items(results,key={it.id}) { song->
                ItemRow(I.Edit,song.title,listOf(song.artist,song.album).filter { it.isNotBlank() }.joinToString(" • "),
                    tail={Cover(song,Modifier.size(48.dp))}) { vm.editTrack(song.id) }
            }
        }
    }
}

internal data class LocalTags(val title:String,val artist:String,val album:String) {
    val valid get()=title.isNotBlank() && listOf(title,artist,album).all { field->
        field.length<=200 && field.none { it.isISOControl() }
    }
    fun trimmed()=LocalTags(title.trim(),artist.trim(),album.trim())
}
private fun Song.tags()=LocalTags(title,artist,album)

// A scan or restore can finish while the form is open. Only write the version the user saw.
internal suspend fun Ouvira.changeTags(owner:ProfileLibrary,expected:Song,tags:LocalTags?):Boolean {
    if(owner!==profiles.active || tags!=null && !tags.valid) return false
    return owner.db.withTransaction {
        val dao=owner.db.dao()
        val current=dao.find(expected.id) ?: return@withTransaction false
        if(owner!==profiles.active || current.hidden || current.trashed || !permits(current) ||
            current.revision!=expected.revision || current.tags()!=expected.tags() ||
            current.originalTitle!=expected.originalTitle) return@withTransaction false
        val clean=tags?.trimmed()
        if(clean==null || clean==LocalTags(current.originalTitle.orEmpty(),current.originalArtist.orEmpty(),
                current.originalAlbum.orEmpty()) && current.originalTitle!=null)
            dao.resetTags(current.id)==1
        else dao.editTags(current.id,clean.title,clean.artist,clean.album)==1
    }
}

@Composable internal fun TrackEditor(vm:LibraryModel) {
    val id=vm.editingId
    val owner=remember(vm){vm.app.profiles.active}
    val track by remember(vm,id){vm.dao.observeTrack(id)}.collectAsStateWithLifecycle(null)
    val index by vm.library.collectAsStateWithLifecycle()
    val song=track?.takeIf { owner===vm.app.profiles.active && id in index.byId && vm.app.permits(it) }
    val actions=LocalActions.current
    Column {
        Top("Editar informações",vm::back)
        if(song==null) {
            Label("Faixa indisponível neste perfil.",modifier=Modifier.padding(20.dp))
            return@Column
        }
        key(id,song.revision,song.tags()) {
            var title by rememberSaveable { mutableStateOf(song.title) }
            var artist by rememberSaveable { mutableStateOf(song.artist) }
            var album by rememberSaveable { mutableStateOf(song.album) }
            var reset by remember { mutableStateOf("") }
            var saving by remember { mutableStateOf(false) }
            val tags=LocalTags(title,artist,album)
            fun save(value:LocalTags?) {
                if(saving) return
                saving=true
                vm.task {
                    try {
                        val ok=vm.app.changeTags(owner,song,value)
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
                    Column {
                        TextButton({actions.cover(id)}){Text("Escolher capa")}
                        if(File(song.art).name.startsWith("custom-"))
                            TextButton({reset="cover"}){Text("Restaurar capa")}
                    }
                }
                if(!FamilyGate.isProtected(vm.app,owner.id))
                    OutlinedButton({vm.lookupMetadata(id)},Modifier.fillMaxWidth(),enabled=!saving && tags==song.tags()){
                        Text("Buscar dados e capa")
                    }
                Label("Alterações só neste perfil. O arquivo de música permanece intacto.",14,muted,lines=3)
                OutlinedTextField(title,{title=it},Modifier.fillMaxWidth(),label={Text("Título")},singleLine=true,
                    isError=title.isBlank() || title.length>200)
                OutlinedTextField(artist,{artist=it},Modifier.fillMaxWidth(),label={Text("Artista")},singleLine=true,
                    isError=artist.length>200)
                OutlinedTextField(album,{album=it},Modifier.fillMaxWidth(),label={Text("Álbum")},singleLine=true,
                    isError=album.length>200)
                if(!tags.valid) Label("Informe um título e use até 200 caracteres por campo, sem quebras de linha.",
                    14,muted,lines=3)
                Button({save(tags)},Modifier.fillMaxWidth(),enabled=tags.valid && tags.trimmed()!=song.tags() && !saving){
                    Text("Salvar alterações")
                }
                if(song.originalTitle!=null) TextButton({reset="tags"},Modifier.fillMaxWidth(),enabled=!saving){
                    Text("Restaurar informações originais")
                }
            }
            if(reset.isNotEmpty()) {
                val cover=reset=="cover"
                AlertDialog(onDismissRequest={reset=""},title={Text(if(cover) "Restaurar capa?" else "Restaurar informações?")},
                    text={Text(if(cover) "A capa voltará a ser automática. A imagem original será preservada."
                        else listOfNotNull(song.originalTitle,song.originalArtist,song.originalAlbum).joinToString("\n"))},
                    dismissButton={TextButton({reset=""}){Text("Cancelar")}},
                    confirmButton={TextButton({
                        reset=""
                        if(cover) vm.task {
                            val ok=owner===vm.app.profiles.active && owner.files.restoreCover(id,song.art)
                            vm.message(if(ok) "Capa automática restaurada." else "A capa mudou. Confira a faixa.")
                        } else save(null)
                    }){Text("Restaurar")}})
            }
        }
    }
}
