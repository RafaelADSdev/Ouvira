package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal class MenuEntry(
    val route: String, val icon: ImageVector, val title: String,
    aliases: String = "", val subtitle: String = ""
) {
    val searchText = "$title $subtitle $aliases".folded()
}

private val sections = linkedMapOf(
    "Conta e preferências" to listOf(
        MenuEntry("account", I.CloudSync, "Conta Ouvira", "login entrar senha sincronizar aparelhos"),
        MenuEntry("profiles", I.AccountCircle, "Perfis locais", "família controle parental pin"),
        MenuEntry("settings", I.Settings, "Configurações", "tema aparência cores opções android auto carro"),
        MenuEntry("groups", I.Groups, "Grupos e permissões", "bloqueios acesso"),
        MenuEntry("about", I.Info, "Sobre e privacidade", "diagnóstico suporte versão ajuda relatório")
    ),
    "Ouvir e compartilhar" to listOf(
        MenuEntry("sound", I.Speaker, "Áudio e filas", "equalizador eq volume fones saída"),
        MenuEntry("sessions", I.Bookmarks, "Sessões salvas", "retomar restaurar fila"),
        MenuEntry("connect", I.Devices, "Ouvira Connect", "pc cast chromecast tv controle remoto amigos"),
        MenuEntry("party", I.Celebration, "Festa local", "convidados votar"),
        MenuEntry("timer", I.Bedtime, "Temporizador", "dormir parar tempo")
    ),
    "Biblioteca e descoberta" to listOf(
        MenuEntry("discover", I.Search, "Integrações e busca", "spotify youtube music serviços pendências"),
        MenuEntry("recognize", I.Mic, "Reconhecer música", "identificar microfone trecho"),
        MenuEntry("imports", I.PlaylistAdd, "Importar playlists", "spotify youtube csv m3u arquivo"),
        MenuEntry("manageLibrary", I.LibraryMusic, "Gerenciar biblioteca", "restaurar capa metadados",
            "Backup, edições e duplicatas"),
        MenuEntry("refresh", I.Sync, "Atualizar biblioteca", "sincronizar pastas")
    ),
    "Arquivos e acesso offline" to listOf(
        MenuEntry("downloads", I.Download, "Downloads", "baixar modo viagem offline"),
        MenuEntry("sources", I.FolderOpen, "Pastas e contas", "google drive arquivos fontes"),
        MenuEntry("storage", I.Storage, "Armazenamento e nuvens", "espaço onedrive dropbox nas")
    )
)

internal fun menuResults(query: String, restricted: Boolean): Map<String, List<MenuEntry>> {
    val words = query.folded().split(Regex("\\s+")).filter(String::isNotEmpty)
    return sections.mapValues { (_, entries) ->
        entries.filter { entry ->
            !(restricted && entry.route == "recognize") && words.all { it in entry.searchText }
        }
    }.filterValues { it.isNotEmpty() }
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
    LaunchedEffect(query) { scroll.scrollTo(0) }

    Column(Modifier.fillMaxWidth().imePadding()) {
        OutlinedTextField(query, { query = it.take(80) }, singleLine = true,
            label = { Text("Buscar opção") }, leadingIcon = { Icon(I.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) Action(I.Close, "Limpar busca de opções") { query = "" } },
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp))
        Column(Modifier.verticalScroll(scroll).padding(bottom = 16.dp)) {
            if (results.isEmpty()) {
                Label("Nenhuma opção encontrada. Tente outro termo.", 15, muted,
                    modifier = Modifier.padding(20.dp), lines = 3)
                TextButton({ query = "" }, Modifier.padding(horizontal = 12.dp)) { Text("Mostrar todas") }
            }
            results.entries.forEachIndexed { index, (group, entries) ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                Label(group, 14, lilac, FontWeight.Bold,
                    Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() }, lines = 2)
                for (entry in entries) {
                    ItemRow(entry.icon, entry.title, if (entry.route == "profiles") profile else entry.subtitle) {
                        when (entry.route) {
                            "timer" -> vm.show("timer")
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
