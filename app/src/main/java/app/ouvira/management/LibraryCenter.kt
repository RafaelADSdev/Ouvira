package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun LibraryCenter(vm: LibraryModel) {
    val library by vm.library.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var editedOnly by rememberSaveable { mutableStateOf(false) }
    val songs = library.songs
    val results by produceState<List<Song>?>(null, songs, query, editedOnly) {
        val text = query.folded().trim()
        val only = editedOnly
        value = withContext(Dispatchers.Default) {
            songs.filter { song ->
                !song.trashed && (!only || song.originalTitle != null) &&
                    (text.isEmpty() || text in song.searchText || text in song.originalTitle.orEmpty().folded())
            }
        }
    }
    val tracks = results
    val playerInset = LocalPlayerInset.current
    val colors = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f)) {
            Top("Gerenciar biblioteca", vm::back)
            LazyColumn(
                modifier = Modifier.weight(1f).padding(bottom = playerInset),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)
            ) {
                item("tools") {
                    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainer) {
                        Column {
                            LibraryTool(I.ImportExport, "Backup e restauração", "Leve seus dados para outro aparelho") {
                                vm.go("libraryBackup")
                            }
                            if (!FamilyGate.isProtected(vm.app, vm.app.profiles.active.id)) {
                                LibraryToolDivider()
                                LibraryTool(I.Album, "Sugerir dados e capas", "Confira sugestões para suas músicas") {
                                    vm.lookupMetadata()
                                }
                            }
                            LibraryToolDivider()
                            LibraryTool(I.ContentCopy, "Revisar duplicatas", "Compare as cópias antes de decidir") {
                                vm.go("duplicates")
                            }
                        }
                    }
                }
                item("search") {
                    Column(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 2.dp)) {
                        Label(
                            "Informações e capas", 20, weight = FontWeight.Bold,
                            modifier = Modifier.padding(bottom = 10.dp).semantics { heading() }
                        )
                        LibraryCenterSearch(query) { query = it }
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Label(
                                tracks?.let { numberSongs(it.size) }.orEmpty(), 13, muted,
                                modifier = Modifier.weight(1f), lines = 2
                            )
                            FilterChip(
                                selected = editedOnly,
                                onClick = { editedOnly = !editedOnly },
                                label = { Text("Só editadas") },
                                leadingIcon = {
                                    Icon(
                                        if (editedOnly) I.Check else I.Edit, null,
                                        Modifier.size(FilterChipDefaults.IconSize)
                                    )
                                },
                                shape = RoundedCornerShape(12.dp)
                            )
                        }
                    }
                }
                if (tracks != null && tracks.isEmpty()) {
                    item("empty") {
                        Label(
                            if (editedOnly) "Nenhuma edição encontrada." else "Nenhuma faixa encontrada.",
                            14, muted, modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                            lines = 3
                        )
                    }
                }
                items(tracks.orEmpty(), key = { "track:${it.id}" }) { song ->
                    LibraryCenterTrack(song) { vm.editTrack(song.id) }
                }
            }
        }
    }
}

@Composable
private fun LibraryTool(icon: ImageVector, title: String, description: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), color = Color.Transparent) {
        Row(
            Modifier.heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(shape = RoundedCornerShape(12.dp), color = colors.secondaryContainer) {
                Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(19.dp), tint = lilac)
                }
            }
            Column(Modifier.weight(1f)) {
                Label(title, 15, weight = FontWeight.Bold, lines = 2)
                Label(description, 12, muted, lines = 3)
            }
            Icon(I.KeyboardArrowRight, null, Modifier.size(19.dp), tint = muted)
        }
    }
}

@Composable
private fun LibraryToolDivider() {
    HorizontalDivider(
        Modifier.padding(start = 60.dp, end = 12.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .42f)
    )
}

@Composable
private fun LibraryCenterSearch(query: String, onQueryChange: (String) -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Buscar música, artista ou álbum" },
        singleLine = true,
        placeholder = { Label("Música, artista ou álbum", 14, muted) },
        leadingIcon = { Icon(I.Search, null, Modifier.size(22.dp), tint = muted) },
        trailingIcon = if (query.isNotEmpty()) {
            { Action(I.Close, "Limpar busca", muted, 20) { onQueryChange("") } }
        } else null,
        shape = RoundedCornerShape(16.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = colors.surfaceContainerHigh,
            unfocusedContainerColor = colors.surfaceContainer,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        ),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() })
    )
}

@Composable
private fun LibraryCenterTrack(song: Song, onClick: () -> Unit) {
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth(), color = Color.Transparent,
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            Modifier.heightIn(min = 64.dp).padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Cover(song, Modifier.size(46.dp), rounded = 10)
            Column(Modifier.weight(1f)) {
                Label(song.title, 15, weight = FontWeight.SemiBold, lines = 2)
                val details = listOf(song.artist, song.album).filter { it.isNotBlank() }
                    .distinct().joinToString(" • ")
                if (details.isNotEmpty()) Label(details, 12, muted)
            }
            Icon(I.Edit, null, Modifier.padding(end = 6.dp).size(18.dp), tint = muted)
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
