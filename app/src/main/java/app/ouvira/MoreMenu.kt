package app.ouvira

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val menuWord = Regex("[\\p{L}\\p{N}]+")
private val menuStopWords = setOf(
    "a", "o", "as", "os", "de", "da", "do", "das", "dos", "e", "em", "no", "na", "nos", "nas", "para", "por",
    "com", "pelo", "pela", "meu", "minha", "meus", "minhas", "como", "onde", "quero", "abrir", "achar", "encontrar", "ver"
)

private fun menuWords(text: String) = menuWord.findAll(text.folded()).map { it.value }.toList()

internal class MenuEntry(
    val route: String,
    val icon: ImageVector,
    val title: String,
    aliases: String,
    val subtitle: String = "",
    val hint: String = subtitle,
    val searchOnly: Boolean = false
) {
    private val titleWords = menuWords(title)
    private val keywords = menuWords("$subtitle $hint $aliases").toSet()

    fun searchScore(words: List<String>): Int? {
        var score = 0
        for (word in words) {
            score += when {
                word in titleWords -> 4
                word in keywords -> 3
                titleWords.any { word.matchesMenuWord(it) } -> 2
                keywords.any { word.matchesMenuWord(it) } -> 1
                else -> return null
            }
        }
        if (words == titleWords.filterNot(menuStopWords::contains)) score += 5
        return score
    }
}

private fun String.matchesMenuWord(word: String) =
    word.startsWith(this) || (length > 3 && endsWith('s') && dropLast(1) == word)

private val menuSections = linkedMapOf(
    "Perfil e preferências" to listOf(
        MenuEntry("profiles", I.AccountCircle, "Perfis locais", "família controle parental pin trocar criar perfil infantil",
            hint = "Trocar perfil e controle parental"),
        MenuEntry("settings", I.Settings, "Configurações", "tema aparência modo escuro claro amoled cores opções android auto carro widget origem crossfade transição ajustes"),
        MenuEntry("account", I.CloudSync, "Conta Ouvira", "login entrar senha sincronizar aparelhos cadastro visitante")
    ),
    "Reprodução" to listOf(
        MenuEntry("listening", I.History, "Minha escuta", "histórico estatísticas músicas artistas mais ouvidos ouvidas tempo retrospectiva replay",
            subtitle = "Estatísticas e Replay"),
        MenuEntry("sound", I.Speaker, "Áudio e filas", "volume uniforme normalizar fones saída som reprodução nivelamento"),
        MenuEntry("sessions", I.Bookmarks, "Sessões salvas", "retomar restaurar guardar recuperar fila reprodução sincronizar filas"),
        MenuEntry("timer", I.Bedtime, "Temporizador", "dormir desligar parar pausar música tempo sleep alarme"),
        MenuEntry("eq", I.Tune, "Equalizador", "eq ajustar som graves grave agudos médio bass aumentar reforçar preset frequência bandas fones", searchOnly = true),
        MenuEntry("lyrics", I.Lyrics, "Letra sincronizada", "letras música lrc legenda cantar karaokê sincronizar adicionar arquivo",
            hint = "Letra da faixa atual", searchOnly = true),
        MenuEntry("queue", I.QueueMusic, "Fila de reprodução", "fila atual próximas músicas tocar seguir ordem reordenar organizar editar remover faixas sequência",
            hint = "Mostra as faixas da fila atual", searchOnly = true),
        MenuEntry("multiQueue", I.QueueMusic, "Minhas filas", "multifilas multifila criar alternar trocar independentes separadas múltiplas fila",
            hint = "Crie e alterne entre filas independentes", searchOnly = true)
    ),
    "Biblioteca e downloads" to listOf(
        MenuEntry("sources", I.FolderOpen, "Pastas e contas", "google drive arquivos fontes celular local cartão sd adicionar incluir selecionar importar música músicas mp3 offline",
            hint = "Adicionar pasta ou selecionar arquivos"),
        MenuEntry("downloads", I.Download, "Downloads", "baixar salvar música playlist importar link url mp3 áudio fila",
            hint = "Baixar por link e ver músicas baixadas"),
        MenuEntry("travel", I.Luggage, "Modo Viagem 2.0", "viagens viajar offline sem internet sinal avião playlist salvar ouvir músicas"),
        MenuEntry("downloadSettings", I.Settings, "Ajustes de downloads", "pasta fila drive dados móveis wifi cópias offline"),
        MenuEntry("manageLibrary", I.LibraryMusic, "Gerenciar biblioteca", "restaurar restauração cópia segurança exportar salvar levar migrar transferir capa tags metadados corrigir limpar organização biblioteca",
            subtitle = "Backup, edições e duplicatas", hint = "Backup e restauração, edições e duplicatas"),
        MenuEntry("discover", I.Search, "Integrações e busca", "spotify youtube music serviços pendências faixas faltantes procurar catálogo"),
        MenuEntry("imports", I.PlaylistAdd, "Importar playlists", "spotify youtube csv m3u arquivo lista migração transferir trazer músicas"),
        MenuEntry("recognize", I.Mic, "Reconhecer música", "identificar microfone trecho descoberta shazam qual música"),
        MenuEntry("storage", I.Storage, "Armazenamento e nuvens", "espaço onedrive dropbox nas cache pasta destino liberar memória disco"),
        MenuEntry("refresh", I.Sync, "Atualizar biblioteca", "sincronizar pastas reescanear atualizar escanear reindexar", searchOnly = true)
    ),
    "Conexões e suporte" to listOf(
        MenuEntry("connect", I.Devices, "Ouvira Connect", "pc cast chromecast tv televisão transmitir enviar espelhar som caixa controle remoto amigos parear windows",
            hint = "Google Cast, biblioteca do PC e controle remoto"),
        MenuEntry("party", I.Celebration, "Festa local", "convidados votar votação sala anfitrião compartilhada"),
        MenuEntry("groups", I.Groups, "Grupos e permissões", "bloqueios acesso compartilhar membros autorização"),
        MenuEntry("about", I.Info, "Sobre e privacidade", "diagnóstico suporte versão ajuda relatório dados")
    )
)

internal fun menuResults(query: String, restricted: Boolean): Map<String, List<MenuEntry>> {
    val words = menuWords(query).filterNot(menuStopWords::contains).distinct()
    if (words.isEmpty()) return menuSections.mapValues { (_, entries) ->
        entries.filter { !it.searchOnly && (!restricted || it.route != "recognize") }
    }

    return menuSections.mapValues { (_, entries) ->
        entries.mapNotNull { entry ->
            if (restricted && entry.route == "recognize") null
            else entry.searchScore(words)?.let { entry to it }
        }.sortedByDescending { (_, score) -> score }
    }.filterValues { it.isNotEmpty() }
        .entries.sortedByDescending { (_, matches) -> matches.first().second }
        .associate { (section, matches) -> section to matches.map { (entry, _) -> entry } }
}

@Composable internal fun MoreMenu(vm: LibraryModel) {
    val app = vm.app
    val owner = app.profiles.active
    val revision by FamilyGate.revision(app).collectAsStateWithLifecycle()
    val restricted = remember(owner, revision) { FamilyGate.isProtected(app, owner.id) }
    val profile = remember(owner) { app.profiles.list()[owner.id].orEmpty() }
    var query by remember(owner) { mutableStateOf("") }
    val results = remember(query, restricted) { menuResults(query, restricted) }
    val scroll = rememberScrollState()
    val focus = LocalFocusManager.current
    val library by vm.library.collectAsStateWithLifecycle()
    val hasCurrentTrack = library.byId[vm.current]?.let { app.permits(it) } == true
    LaunchedEffect(owner, query) { scroll.scrollTo(0) }

    Box(Modifier.fillMaxWidth().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 16.dp)) {
            OutlinedTextField(
                query, { query = it.take(80) }, singleLine = true,
                label = { Text("Buscar opção") }, leadingIcon = { Icon(I.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) Action(I.Close, "Limpar busca de opções") { query = "" } },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
            )
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(bottom = 16.dp)) {
                if (results.isEmpty()) {
                    Label("Nenhuma opção encontrada. Tente outro termo.", 15, muted,
                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp), lines = 3)
                    TextButton({ query = "" }) { Text("Mostrar todas") }
                }
                for ((group, entries) in results) {
                    Label(group, 14, lilac, FontWeight.Bold,
                        Modifier.padding(start = 12.dp, top = 12.dp, bottom = 6.dp).semantics { heading() }, lines = 2)
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Column {
                            for (entry in entries) {
                                val unavailable = when (entry.route) {
                                    "lyrics" -> !hasCurrentTrack
                                    "queue" -> vm.queue.isEmpty()
                                    else -> false
                                }
                                val summary = when {
                                    entry.route == "profiles" -> profile
                                    unavailable && entry.route == "lyrics" -> "Toque uma música para ver a letra"
                                    unavailable -> "Adicione músicas à fila para abrir"
                                    query.isBlank() -> entry.subtitle
                                    entry.route == "connect" && restricted -> "Controle remoto entre aparelhos"
                                    else -> entry.hint
                                }
                                MenuRow(entry, summary, enabled = !unavailable) {
                                    if (app.profiles.active !== owner) return@MenuRow
                                    if (entry.route == "recognize" && FamilyGate.isProtected(app, owner.id)) return@MenuRow
                                    if (entry.route == "lyrics") {
                                        val track = vm.library.value.byId[vm.current] ?: return@MenuRow
                                        if (!app.permits(track)) return@MenuRow
                                    }
                                    if (entry.route == "queue" && vm.queue.isEmpty()) return@MenuRow
                                    focus.clearFocus()
                                    when (entry.route) {
                                        "timer", "eq", "queue", "lyrics" -> vm.show(entry.route)
                                        "refresh" -> {
                                            vm.panel = null
                                            vm.task { app.files.sync(); vm.message("Biblioteca atualizada.") }
                                        }
                                        else -> vm.go(entry.route)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun MenuRow(entry: MenuEntry, summary: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(entry.icon, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(entry.title, color = colors.onSurface, style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold)
            if (summary.isNotBlank()) Text(summary, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (enabled) Icon(I.ChevronRight, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
    }
}
