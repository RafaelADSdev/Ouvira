package app.ouvira.access

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.automirrored.rounded.FactCheck
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ouvira.*
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date
import java.util.UUID

/** Música e origem da biblioteca real, reduzidas ao que esta tela precisa. */
data class AccessTrack(val id: String, val title: String, val artist: String, val source: String)
private const val DAY = 86_400_000L

@Composable fun AccessScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as Ouvira
    val store = remember { AccessStore.get(context) }
    val state by store.state.collectAsState()
    val profiles by remember { Profiles.watch(context) }.collectAsState(remember { Profiles.read(context) })
    val songs by remember { app.dao.watchRows() }.collectAsState(emptyList())
    val names by remember { app.dao.sources() }.collectAsState(emptyList())
    val tracks = remember(songs) { songs.map { AccessTrack(it.id, it.title, it.artist, it.source) } }
    val sources = remember(songs, names) {
        val known = names.associate { it.id to it.name }
        (known.keys + songs.map { it.source }).associateWith { known[it] ?: "Arquivos selecionados" }
    }
    AccessContent(state, profiles, tracks, sources, onBack, { store.startOver() }) { change -> store.update(change) }
}

/** Tela sem acesso a disco. [update] lança [AccessRefused] quando a mudança não é permitida. */
@Composable internal fun AccessContent(state: AccessState, profiles: ProfileList, tracks: List<AccessTrack>, sources: Map<String, String>,
    onBack: () -> Unit, startOver: () -> Unit, update: (AccessState.() -> AccessState) -> Unit) {
    var pages by rememberSaveable { mutableStateOf(arrayListOf("home")) }
    var error by rememberSaveable { mutableStateOf("") }
    val now by produceState(System.currentTimeMillis(), state) { while (true) { value = System.currentTimeMillis(); delay(30_000) } }
    val ui = remember(state, profiles, tracks, sources, now) {
        AccessUi(state, profiles, tracks, sources, now, { pages = ArrayList(pages + it); error = "" }) { change ->
            try { update(change); error = ""; true } catch (e: AccessRefused) { error = e.message.orEmpty(); false }
        }
    }
    fun back() { error = ""; if (pages.size > 1) pages = ArrayList(pages.dropLast(1)) else onBack() }
    BackHandler { back() }
    val page = pages.last()
    val key = page.substringAfter('/', "")
    val group = state.groups.firstOrNull { it.id == key.substringBefore('|') }
    // Trocar de perfil não deixa aberta uma área do perfil anterior.
    var owner by rememberSaveable { mutableStateOf(profiles.active) }
    LaunchedEffect(profiles.active) { if (owner != profiles.active) { owner = profiles.active; pages = arrayListOf("home"); error = "" } }
    if (owner != profiles.active) return

    key(page) {
        Column(Modifier.fillMaxSize()) {
            Top(when (page.substringBefore('/')) {
                "home" -> "Perfis e grupos"; "newGroup" -> "Criar grupo"; "join" -> "Usar convite"; "sources" -> "Origens bloqueadas"
                "group" -> group?.name ?: "Grupo"; "member" -> "Participante"; "share" -> "Compartilhar músicas"; "rule" -> "Nova regra"
                "exception" -> "Nova exceção"; "term" -> "Validade das cópias"; "invite" -> "Convidar"; else -> "Conferir acesso"
            }) { back() }
            if (error.isNotEmpty()) Label(error, 14, MaterialTheme.colorScheme.error, lines = 4,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite })
            when (page.substringBefore('/')) {
                "home" -> Home(ui, startOver)
                "newGroup" -> NewGroup(ui, key.ifEmpty { null }) { back() }
                "join" -> Join(ui) { back() }
                "sources" -> BlockedSources(ui, key)
                else -> if (group == null || !ui.sees(group.id)) Note("Este grupo não está disponível para o perfil ativo.")
                    else when (page.substringBefore('/')) {
                        "group" -> GroupPage(ui, group) { back() }
                        "member" -> MemberForm(ui, group, key.substringAfter('|', "")) { back() }
                        "share" -> ShareForm(ui, group) { back() }
                        "rule" -> RuleForm(ui, group) { back() }
                        "exception" -> ExceptionForm(ui, group, key.substringAfter('|')) { back() }
                        "term" -> TermForm(ui, group) { back() }
                        "invite" -> InviteForm(ui, group)
                        else -> CheckForm(ui, group)
                    }
            }
        }
    }
}

private class AccessUi(val state: AccessState, val profiles: ProfileList, val tracks: List<AccessTrack>, val sources: Map<String, String>,
                       val now: Long, val go: (String) -> Unit, val change: (AccessState.() -> AccessState) -> Boolean) {
    val me = profiles.active
    fun can(group: String, action: AccessAction) = state.can(me, group, action, now)
    fun sees(group: String) = state.membership(me, group, now) != null || can(group, AccessAction.MANAGE_MEMBERS)
    fun source(id: String) = sources[id] ?: "Origem removida"
    fun track(id: String) = tracks.firstOrNull { it.id == id }?.title ?: "Música removida"
    fun until(at: Long?) = if (at == null) "" else "até " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))
    fun rule(r: Rule) = listOfNotNull(r.profile?.let(profiles::name) ?: "Todos", r.track?.let(::track) ?: r.source?.let(::source), until(r.until).ifEmpty { null },
        if (r.inherit) "vale nos subgrupos" else null).joinToString(" · ")
}

@Composable private fun Scroll(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 28.dp + LocalPlayerInset.current), content = content)
@Composable private fun Heading(text: String) = Label(text, 14, lilac, FontWeight.Bold, Modifier.padding(start = 20.dp, top = 20.dp, bottom = 6.dp))
@Composable private fun Note(text: String) = Label(text, 14, muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp), lines = 8)
@Composable private fun Submit(text: String, enabled: Boolean = true, click: () -> Unit) =
    Button(click, Modifier.padding(20.dp).fillMaxWidth().heightIn(min = 52.dp), enabled = enabled) { Text(text) }
@Composable private fun Field(value: String, label: String, change: (String) -> Unit) =
    OutlinedTextField(value, change, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), singleLine = true, label = { Text(label) })
@Composable private fun Switched(title: String, note: String, value: Boolean, click: () -> Unit) =
    ItemRow(I.AccountTree, title, note, tail = { Switch(value, null) }, click = click)

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun <T> Choice(label: String, options: List<Pair<T, String>>, value: T, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { open = it }, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        OutlinedTextField(options.firstOrNull { it.first == value }?.second.orEmpty(), {}, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            readOnly = true, singleLine = true, label = { Text(label) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) })
        ExposedDropdownMenu(open, { open = false }) {
            options.forEach { (id, name) -> DropdownMenuItem({ Text(name) }, { open = false; pick(id) }) }
        }
    }
}
@Composable private fun Deadline(days: Int, pick: (Int) -> Unit) =
    Choice("Prazo", listOf(0 to "Sem prazo", 1 to "1 dia", 7 to "7 dias", 30 to "30 dias"), days, pick)
private fun deadline(days: Int) = if (days == 0) null else System.currentTimeMillis() + days * DAY

/** Busca com limite de resultados, para bibliotecas grandes não montarem milhares de linhas. */
@Composable private fun TrackField(ui: AccessUi, value: String?, optional: Boolean, pick: (String?) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    if (value != null) {
        ItemRow(I.MusicNote, ui.track(value), "Toque para trocar", true) { pick(null) }
        return
    }
    Field(query, if (optional) "Buscar música (vazio vale para todas)" else "Buscar música") { query = it }
    val found = remember(query, ui.tracks) {
        val text = query.folded()
        if (text.isEmpty()) emptyList() else ui.tracks.asSequence().filter { text in "${it.title} ${it.artist}".folded() }.take(20).toList()
    }
    if (query.isNotBlank() && found.isEmpty()) Note("Nenhuma música encontrada.")
    found.forEach { track -> ItemRow(I.MusicNote, track.title, "${track.artist} · ${ui.source(track.source)}") { pick(track.id) } }
}
@Composable private fun Ask(title: String, text: String, yes: String, no: () -> Unit, confirm: () -> Unit) =
    AlertDialog(no, { TextButton({ no(); confirm() }) { Text(yes) } }, dismissButton = { TextButton(no) { Text("Cancelar") } },
        title = { Text(title) }, text = { Text(text) })

@Composable private fun Home(ui: AccessUi, startOver: () -> Unit) = Scroll {
    val state = ui.state
    if (state.damaged) {
        var ask by remember { mutableStateOf(false) }
        Note("As permissões salvas não puderam ser lidas. Os grupos e os outros perfis ficam bloqueados até você recomeçar.")
        if (ui.me == PRINCIPAL) Submit("Recomeçar grupos e regras") { ask = true }
        if (ask) Ask("Recomeçar?", "Grupos, regras e bloqueios serão refeitos do zero. As músicas não mudam.", "Recomeçar", { ask = false }, startOver)
        return@Scroll
    }
    val otherProfiles = ui.profiles.names.filterKeys { it != ui.me }
    val groups = state.groups.filter { ui.sees(it.id) }
    val originsBlocked = state.blocks.filter { it.group == null }.groupingBy { it.profile }.eachCount()

    Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(26.dp)) {
            ActiveProfile(ui.profiles.name(ui.me), blockedOriginsLabel(originsBlocked[ui.me] ?: 0))

            if (otherProfiles.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AccessHomeHeading("Outros perfis neste aparelho")
                    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column {
                            otherProfiles.entries.forEachIndexed { index, (id, name) ->
                                if (index > 0) HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                                val click: (() -> Unit)? = if (ui.me == PRINCIPAL) { { ui.go("sources/$id") } } else null
                                val note = blockedOriginsLabel(originsBlocked[id] ?: 0)
                                    .ifEmpty { if (click != null) "Escolher origens bloqueadas" else "" }
                                AccessHomeRow(I.Person, name, note, click)
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AccessHomeHeading("Grupos locais")
                Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    if (groups.isEmpty()) {
                        Column(Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            AccessIcon(I.Groups)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Label("Nenhum grupo por enquanto", 17, weight = FontWeight.Bold, lines = 3)
                                Label("Compartilhe músicas com outros perfis deste aparelho.", 14, muted, lines = 5)
                            }
                        }
                    } else {
                        Column {
                            groups.forEachIndexed { index, group ->
                                if (index > 0) HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                                val role = state.membership(ui.me, group.id, ui.now)?.role?.label ?: "Gerencia pelo grupo superior"
                                val parent = group.parent?.let { id -> state.groups.firstOrNull { it.id == id }?.name }
                                val summary = listOfNotNull(role, parent?.let { "em $it" }).joinToString(" · ")
                                AccessHomeRow(I.Groups, group.name, summary) { ui.go("group/${group.id}") }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val shape = RoundedCornerShape(16.dp)
                    Button({ ui.go("newGroup") }, Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = shape) {
                        Icon(I.GroupAdd, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Label("Criar grupo", 15, MaterialTheme.colorScheme.onPrimary, FontWeight.Bold, lines = 3)
                    }
                    TextButton({ ui.go("join") }, Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = shape) {
                        Icon(I.VpnKey, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Label("Usar convite", 15, lilac, FontWeight.Bold, lines = 3)
                    }
                }
            }
        }
    }
}

private fun blockedOriginsLabel(count: Int) = when (count) {
    0 -> ""
    1 -> "1 bloqueio de origem"
    else -> "$count bloqueios de origem"
}

@Composable private fun AccessHomeHeading(title: String) {
    Label(title, 18, weight = FontWeight.ExtraBold, modifier = Modifier.semantics { heading() }, lines = 3)
}

@Composable private fun ActiveProfile(name: String, blocks: String) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp),
        color = lerp(colors.surfaceContainer, colors.primary, .12f)) {
        Box {
            Canvas(Modifier.matchParentSize()) {
                val center = Offset(size.width - 12.dp.toPx(), 8.dp.toPx())
                for (radius in 34..106 step 12) {
                    drawCircle(colors.primary.copy(alpha = .12f), radius.dp.toPx(), center,
                        style = Stroke(width = 1.dp.toPx()))
                }
            }
            Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                AccessIcon(I.Person, 56)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Label("Perfil ativo", 13, lilac, FontWeight.Bold, lines = 2)
                    Label(name, 26, weight = FontWeight.ExtraBold, lines = 3)
                    if (blocks.isNotEmpty()) Label(blocks, 13, muted, lines = 3)
                }
            }
        }
    }
}

@Composable private fun AccessIcon(icon: ImageVector, size: Int = 40) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.size(size.dp), shape = RoundedCornerShape(14.dp),
        color = lerp(colors.surfaceContainerHigh, colors.primary, .16f)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(if (size == 56) 29.dp else 21.dp), tint = colors.primary)
        }
    }
}

@Composable private fun AccessHomeRow(icon: ImageVector, title: String, summary: String, click: (() -> Unit)?) {
    val action = if (click != null) Modifier.clickable(role = SemanticRole.Button, onClick = click) else Modifier
    Row(Modifier.fillMaxWidth().then(action).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AccessIcon(icon)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label(title, 16, weight = FontWeight.Bold, lines = 3)
            if (summary.isNotEmpty()) Label(summary, 13, muted, lines = 4)
        }
        if (click != null) Icon(I.ChevronRight, null, Modifier.size(20.dp), tint = muted)
    }
}

@Composable private fun NewGroup(ui: AccessUi, parent: String?, done: () -> Unit) = Scroll {
    var name by rememberSaveable { mutableStateOf("") }
    if (parent != null) Note("Subgrupo de ${ui.state.groups.firstOrNull { it.id == parent }?.name.orEmpty()}. As regras marcadas para subgrupos também valerão nele.")
    Field(name, "Nome do grupo") { name = it.take(64) }
    Submit("Criar grupo", name.isNotBlank()) { if (ui.change { createGroup(ui.me, name, parent, System.currentTimeMillis()) }) done() }
}

@Composable private fun Join(ui: AccessUi, done: () -> Unit) = Scroll {
    var code by rememberSaveable { mutableStateOf("") }
    Note("O perfil ${ui.profiles.name(ui.me)} entrará no grupo.")
    Field(code, "Código do convite") { code = it.take(40) }
    Submit("Entrar no grupo", code.isNotBlank()) { if (ui.change { acceptInvite(ui.me, code, System.currentTimeMillis()) }) done() }
}

@Composable private fun BlockedSources(ui: AccessUi, profile: String) = Scroll {
    Note("${ui.profiles.name(profile)} não poderá ver nem ouvir músicas das origens bloqueadas, inclusive nos grupos.")
    if (ui.sources.isEmpty()) Note("Adicione uma pasta à biblioteca para poder bloqueá-la.")
    ui.sources.forEach { (id, name) ->
        val blocks = ui.state.blocks.filter { it.group == null && it.profile == profile && it.source == id && it.action == null && (it.until == null || ui.now < it.until) }
        ItemRow(I.Folder, name, if (blocks.isEmpty()) "Liberada" else "Bloqueada", tail = { Switch(blocks.isNotEmpty(), null) }) {
            ui.change {
                val now = System.currentTimeMillis()
                if (blocks.isEmpty()) addBlock(ui.me, SourceBlock(UUID.randomUUID().toString(), id, profile = profile), now)
                else blocks.fold(this) { state, block -> state.removeBlock(ui.me, block.id, now) }
            }
        }
    }
}

@Composable private fun GroupPage(ui: AccessUi, group: Group, done: () -> Unit) = Scroll {
    val state = ui.state
    val id = group.id
    val rules = ui.can(id, AccessAction.MANAGE_RULES)
    val people = ui.can(id, AccessAction.MANAGE_MEMBERS)
    var ask by remember { mutableStateOf("") }
    fun now() = System.currentTimeMillis()
    @Composable fun Remove(desc: String, change: AccessState.() -> AccessState) = Action(I.RemoveCircleOutline, desc, muted) { ui.change(change) }

    val waiting = state.approvals.filter { it.request.group == id && it.status == ApprovalStatus.PENDING }
    if (rules && waiting.isNotEmpty()) {
        Heading("Pedidos pendentes")
        waiting.forEach { item ->
            val what = "${ui.profiles.name(item.request.profile)}: ${item.request.action.label}"
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                Column(Modifier.weight(1f)) { Label(what, 16, weight = FontWeight.SemiBold, lines = 2); item.request.track?.let { Label(ui.track(it), 13, muted) } }
                Action(I.Close, "Recusar $what") { ui.change { decideApproval(ui.me, item.id, false, null, now()) } }
                Action(I.Check, "Aprovar $what por 7 dias", lilac) { ui.change { decideApproval(ui.me, item.id, true, now() + 7 * DAY, now()) } }
            }
        }
        Note("Aprovações valem por 7 dias.")
    }

    Heading("Participantes")
    state.members.filter { it.group == id }.sortedByDescending { it.role.rank }.forEach { m ->
        val ended = m.until != null && ui.now >= m.until
        ItemRow(I.Person, ui.profiles.name(m.profile), listOf(m.role.label, if (ended) "vencido" else ui.until(m.until)).filter { it.isNotEmpty() }.joinToString(" · ")) {
            if (people && m.role != Role.OWNER) ui.go("member/$id|${m.profile}")
        }
    }
    if (people) ItemRow(I.PersonAdd, "Adicionar perfil", highlight = true) { ui.go("member/$id") }
    if (ui.can(id, AccessAction.INVITE)) {
        state.invites.filter { it.group == id && !it.revoked && ui.now < it.until && it.usedBy.size < it.maxUses }.forEach { invite ->
            ItemRow(I.VpnKey, "Convite: ${invite.role.label}", ui.until(invite.until), tail = { Remove("Revogar convite") { revokeInvite(ui.me, invite.id, now()) } }) {}
        }
        ItemRow(I.VpnKey, "Criar convite") { ui.go("invite/$id") }
    }

    Heading("Músicas compartilhadas")
    val shares = state.shares.filter { it.group == id }
    if (shares.isEmpty()) Note("Nada foi compartilhado. Participar do grupo não abre a biblioteca pessoal de ninguém.")
    shares.forEach { share ->
        ItemRow(if (share.track == null) I.Folder else I.MusicNote, share.track?.let(ui::track) ?: ui.source(share.source), ui.until(share.until),
            tail = { if (rules) Remove("Deixar de compartilhar") { unshare(ui.me, share.id, now()) } }) {}
    }
    if (ui.can(id, AccessAction.ADD_TRACK)) ItemRow(I.Add, "Compartilhar músicas", highlight = true) { ui.go("share/$id") }

    Heading("Regras")
    val path = state.path(id).orEmpty().map { it.id }
    val active = state.rules.filter { (it.group == id || it.inherit && it.group in path) && (it.until == null || ui.now < it.until) }
    if (active.isEmpty()) Note("Vale o padrão de cada função.")
    active.forEach { rule ->
        val controls = ui.can(rule.group, AccessAction.MANAGE_RULES)
        val origin = if (rule.group == id) "" else " · herdada de ${state.groups.firstOrNull { it.id == rule.group }?.name}"
        ItemRow(if (rule.effect == Effect.ALLOW) I.CheckCircle else I.Block, "${rule.effect.label}: ${rule.action.label}", ui.rule(rule) + origin,
            tail = { if (controls && rule.group == id) Remove("Remover regra ${rule.action.label}") { removeRule(ui.me, rule.id, now()) } }) {
            if (controls && rule.effect != Effect.ALLOW && rule.action.onTrack) ui.go("exception/$id|${rule.id}")
        }
        state.exceptions.filter { it.rule == rule.id && it.group == id && (it.until == null || ui.now < it.until) }.forEach { e ->
            ItemRow(I.SubdirectoryArrowRight, "Exceção para ${ui.profiles.name(e.profile)}", listOf(ui.track(e.track), ui.until(e.until)).filter { it.isNotEmpty() }.joinToString(" · "),
                tail = { if (controls) Remove("Remover exceção") { removeException(ui.me, e.id, now()) } }) {}
        }
    }
    if (rules) {
        ItemRow(I.Add, "Nova regra", highlight = true) { ui.go("rule/$id") }
        if (active.any { it.effect != Effect.ALLOW && it.action.onTrack }) Note("Toque em um bloqueio para abrir uma exceção.")
        val term = state.terms.firstOrNull { it.group == id && it.profile == null && it.playlist == null && it.track == null }
        ItemRow(I.Schedule, "Validade das cópias", when (term?.kind) {
            null -> CopyKind.UNLIMITED.label
            CopyKind.FIXED, CopyKind.EVENT -> ui.until(term.value)
            CopyKind.UNLIMITED -> term.kind.label
            else -> "${term.kind.label}: ${term.value / DAY} dia(s)"
        }) { ui.go("term/$id") }
        Heading("Origens bloqueadas no grupo")
        ui.sources.forEach { (source, name) ->
            val blocks = state.blocks.filter { it.group == id && it.profile == null && it.action == null && it.source == source && (it.until == null || ui.now < it.until) }
            ItemRow(I.Folder, name, if (blocks.isEmpty()) "Liberada" else "Bloqueada, mesmo com exceções", tail = { Switch(blocks.isNotEmpty(), null) }) {
                ui.change {
                    if (blocks.isEmpty()) addBlock(ui.me, SourceBlock(UUID.randomUUID().toString(), source, id), now())
                    else blocks.fold(this) { s, block -> s.removeBlock(ui.me, block.id, now()) }
                }
            }
        }
    }

    Heading("Grupo")
    ItemRow(androidx.compose.material.icons.Icons.AutoMirrored.Rounded.FactCheck, "Conferir acesso", "Veja o que um perfil pode fazer com uma música") { ui.go("check/$id") }
    if (people) ItemRow(I.AccountTree, "Criar subgrupo") { ui.go("newGroup/$id") }
    if (state.membership(ui.me, id, ui.now)?.role.let { it != null && it != Role.OWNER })
        ItemRow(androidx.compose.material.icons.Icons.AutoMirrored.Rounded.ExitToApp, "Sair do grupo") { ask = "leave" }
    if (state.authority(ui.me, id, ui.now) == Role.OWNER) ItemRow(I.DeleteOutline, "Excluir grupo") { ask = "delete" }
    when (ask) {
        "leave" -> Ask("Sair do grupo?", "O perfil perde o acesso às músicas do grupo. A biblioteca pessoal não muda.", "Sair", { ask = "" }) {
            if (ui.change { removeMember(ui.me, id, ui.me, now()) }) done()
        }
        "delete" -> Ask("Excluir ${group.name}?", "Participantes, regras e convites serão removidos. As músicas continuam na biblioteca.", "Excluir", { ask = "" }) {
            if (ui.change { deleteGroup(ui.me, id, now()) }) done()
        }
    }
}

@Composable private fun MemberForm(ui: AccessUi, group: Group, profile: String, done: () -> Unit) = Scroll {
    val state = ui.state
    val current = state.members.firstOrNull { it.group == group.id && it.profile == profile }
    val free = ui.profiles.names.keys.filter { id -> state.membership(id, group.id, ui.now) == null }
    val rank = state.authority(ui.me, group.id, ui.now)?.rank ?: 0
    val roles = Role.entries.filter { it.rank < rank }
    var who by rememberSaveable { mutableStateOf(profile.ifEmpty { free.firstOrNull().orEmpty() }) }
    var role by rememberSaveable { mutableStateOf(current?.role ?: Role.MEMBER) }
    var days by rememberSaveable { mutableStateOf(0) }
    var ask by remember { mutableStateOf(false) }
    if (current == null && free.isEmpty()) { Note("Todos os perfis deste aparelho já participam. Crie outro perfil para adicioná-lo."); return@Scroll }
    if (current == null) Choice("Perfil", free.map { it to ui.profiles.name(it) }, who) { who = it }
    else Note(ui.profiles.name(profile) + if (current.until != null) " · prazo atual ${ui.until(current.until)}" else "")
    Choice("Função", roles.map { it to it.label }, role) { role = it }
    Note(role.actions.joinToString { it.label })
    Deadline(days) { days = it }
    Submit("Salvar", who.isNotEmpty()) { if (ui.change { setMember(ui.me, group.id, who, role, deadline(days), System.currentTimeMillis()) }) done() }
    if (current != null) TextButton({ ask = true }, Modifier.padding(horizontal = 20.dp).fillMaxWidth()) { Text("Remover do grupo") }
    if (ask) Ask("Remover participante?", "${ui.profiles.name(profile)} perde o acesso às músicas deste grupo.", "Remover", { ask = false }) {
        if (ui.change { removeMember(ui.me, group.id, profile, System.currentTimeMillis()) }) done()
    }
}

@Composable private fun ShareForm(ui: AccessUi, group: Group, done: () -> Unit) = Scroll {
    var track by rememberSaveable { mutableStateOf<String?>(null) }
    var source by rememberSaveable { mutableStateOf("") }
    var inherit by rememberSaveable { mutableStateOf(false) }
    var days by rememberSaveable { mutableStateOf(0) }
    if (ui.sources.isEmpty()) { Note("Adicione músicas à biblioteca antes de compartilhar."); return@Scroll }
    if (track == null) Choice("Origem inteira", listOf("" to "Escolher só uma música") + ui.sources.toList(), source) { source = it }
    if (source.isEmpty()) TrackField(ui, track, false) { track = it }
    Deadline(days) { days = it }
    Switched("Incluir subgrupos", "Quem participa dos subgrupos também recebe", inherit) { inherit = !inherit }
    val origin = ui.tracks.firstOrNull { it.id == track }?.source ?: source
    Submit("Compartilhar", origin.isNotEmpty()) {
        if (ui.change { share(ui.me, group.id, origin, System.currentTimeMillis(), track, inherit = inherit, until = deadline(days)) }) done()
    }
}

@Composable private fun RuleForm(ui: AccessUi, group: Group, done: () -> Unit) = Scroll {
    var effect by rememberSaveable { mutableStateOf(Effect.DENY) }
    var action by rememberSaveable { mutableStateOf(AccessAction.OFFLINE) }
    var who by rememberSaveable { mutableStateOf("") }
    var track by rememberSaveable { mutableStateOf<String?>(null) }
    var inherit by rememberSaveable { mutableStateOf(true) }
    var days by rememberSaveable { mutableStateOf(0) }
    Choice("Efeito", Effect.entries.map { it to it.label }, effect) { effect = it }
    Choice("Ação", AccessAction.entries.map { it to it.label }, action) { action = it; if (!it.onTrack) track = null }
    Choice("Perfil", listOf("" to "Todos") + ui.state.members.filter { it.group == group.id }.map { it.profile to ui.profiles.name(it.profile) }, who) { who = it }
    if (action.onTrack) TrackField(ui, track, true) { track = it }
    Deadline(days) { days = it }
    Switched("Valer nos subgrupos", "A regra mais restritiva prevalece", inherit) { inherit = !inherit }
    Submit("Salvar regra") {
        val rule = Rule(UUID.randomUUID().toString(), group.id, action, effect, who.ifEmpty { null }, track = track, inherit = inherit, until = deadline(days))
        if (ui.change { addRule(ui.me, rule, System.currentTimeMillis()) }) done()
    }
}

@Composable private fun ExceptionForm(ui: AccessUi, group: Group, id: String, done: () -> Unit) = Scroll {
    val rule = ui.state.rules.firstOrNull { it.id == id }
    if (rule == null) { Note("A regra não existe mais."); return@Scroll }
    val people = ui.state.members.filter { it.group == group.id && (rule.profile == null || it.profile == rule.profile) }.map { it.profile to ui.profiles.name(it.profile) }
    var who by rememberSaveable { mutableStateOf(people.firstOrNull()?.first.orEmpty()) }
    var track by rememberSaveable { mutableStateOf(rule.track) }
    var days by rememberSaveable { mutableStateOf(0) }
    Note("Libera “${rule.action.label}” para uma pessoa e uma música em ${group.name}. Outros bloqueios continuam valendo.")
    Choice("Perfil", people, who) { who = it }
    TrackField(ui, track, false) { track = it }
    Deadline(days) { days = it }
    Submit("Abrir exceção", who.isNotEmpty() && track != null) {
        val song = track
        if (song != null && ui.change { addException(ui.me, rule.id, group.id, who, song, deadline(days), System.currentTimeMillis()) }) done()
    }
}

@Composable private fun TermForm(ui: AccessUi, group: Group, done: () -> Unit) = Scroll {
    var kind by rememberSaveable { mutableStateOf(CopyKind.UNLIMITED) }
    var days by rememberSaveable { mutableStateOf("7") }
    Note("Vale para as cópias internas das músicas do grupo. Arquivos pessoais não vencem.")
    // A validade por evento é definida pela própria festa.
    Choice("Modalidade", (CopyKind.entries - CopyKind.EVENT).map { it to it.label }, kind) { kind = it }
    if (kind != CopyKind.UNLIMITED) Field(days, if (kind == CopyKind.FIXED) "Vence daqui a quantos dias" else "Dias") { text -> days = text.filter(Char::isDigit).take(4) }
    val count = days.toLongOrNull() ?: 0
    Submit("Salvar", kind == CopyKind.UNLIMITED || count > 0) {
        val now = System.currentTimeMillis()
        val value = when (kind) { CopyKind.UNLIMITED -> 0; CopyKind.FIXED -> now + count * DAY; else -> count * DAY }
        if (ui.change { setTerm(ui.me, CopyTerm(UUID.randomUUID().toString(), group.id, kind, value), now) }) done()
    }
}

@Composable private fun InviteForm(ui: AccessUi, group: Group) = Scroll {
    val rank = ui.state.authority(ui.me, group.id, ui.now)?.rank ?: 0
    var role by rememberSaveable { mutableStateOf(Role.MEMBER) }
    var days by rememberSaveable { mutableStateOf(1) }
    var code by rememberSaveable { mutableStateOf("") }
    if (code.isNotEmpty()) {
        SelectionContainer { Label(code.chunked(4).joinToString("-"), 28, lilac, FontWeight.ExtraBold, Modifier.padding(20.dp)) }
        Note("Anote agora: o código não será mostrado de novo. Troque para o outro perfil deste aparelho e abra Usar convite.")
        return@Scroll
    }
    Choice("Função", Role.entries.filter { it.rank < rank }.map { it to it.label }, role) { role = it }
    Choice("Prazo", listOf(1 to "1 dia", 7 to "7 dias", 30 to "30 dias"), days) { days = it }
    Note("O convite vale para uma pessoa e pode ser revogado.")
    Submit("Criar convite") {
        val now = System.currentTimeMillis()
        val fresh = newInviteCode()
        if (ui.change { createInvite(ui.me, group.id, role, fresh, now + days * DAY, now) }) code = fresh
    }
}

@Composable private fun CheckForm(ui: AccessUi, group: Group) = Scroll {
    // Quem não gerencia o grupo consulta apenas o próprio acesso.
    val people = if (!ui.can(group.id, AccessAction.MANAGE_RULES)) listOf(ui.me) else ui.state.members.filter { it.group == group.id }.map { it.profile }.distinct()
    var who by rememberSaveable { mutableStateOf(if (ui.me in people) ui.me else people.firstOrNull().orEmpty()) }
    var track by rememberSaveable { mutableStateOf<String?>(null) }
    if (people.size > 1) Choice("Perfil", people.map { it to ui.profiles.name(it) }, who) { who = it }
    TrackField(ui, track, false) { track = it }
    val song = ui.tracks.firstOrNull { it.id == track } ?: return@Scroll
    AccessAction.entries.filter { it.onTrack }.forEach { action ->
        val request = AccessRequest(who, action, group.id, song.source, song.id)
        val answer = ui.state.decide(request, ui.now)
        val asked = ui.state.approvals.any { it.request == request && it.status == ApprovalStatus.PENDING }
        val mine = answer.status == AccessStatus.NEEDS_APPROVAL && who == ui.me && !asked
        ItemRow(when (answer.status) { AccessStatus.ALLOWED -> I.CheckCircle; AccessStatus.BLOCKED -> I.Block; else -> I.HourglassEmpty },
            action.label, listOf(if (asked && !answer.allowed) "Pedido enviado" else answer.reason.message, ui.until(answer.until)).filter { it.isNotEmpty() }.joinToString(" "), answer.allowed,
            tail = { if (mine) TextButton({ ui.change { askApproval(request, System.currentTimeMillis()) } }) { Text("Pedir") } }) {}
    }
}
