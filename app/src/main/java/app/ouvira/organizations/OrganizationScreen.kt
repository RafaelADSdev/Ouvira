package app.ouvira

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ouvira.access.Role
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable internal fun OrganizationScreen(vm: LibraryModel, onBack: () -> Unit) {
    val panel = remember(vm) {
        OrgPanel { linkedCloud(vm)?.let { cloud -> OrgLink(cloud.profile, cloud.device) { method, body -> cloud.call(method, body) } } }
    }
    OrganizationContent(panel, onBack) { if (vm.stack.getOrNull(vm.stack.size - 2) == "sync") vm.back() else vm.go("sync") }
}

/** O que as páginas usam: [run] executa uma ação por vez e chama `done` só se o servidor confirmar. */
private class OrgUi(val panel: OrgPanel, val go: (String) -> Unit, val run: (done: () -> Unit, work: suspend (OrgLink) -> String) -> Unit)

@Composable internal fun OrganizationContent(panel: OrgPanel, onBack: () -> Unit, onLink: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pages by rememberSaveable { mutableStateOf(arrayListOf("home")) }
    var revision by remember { mutableIntStateOf(0) }
    var sending by remember { mutableStateOf(false) }
    val page = pages.last()
    val kind = page.substringBefore('/')
    val key = page.substringAfter('/', "")
    val group = if (kind == "home" || kind == "join") null else key.substringBefore('|').ifEmpty { null }

    fun back() { panel.note = ""; if (pages.size > 1) pages = ArrayList(pages.dropLast(1)) else onBack() }
    val ui = remember(panel) {
        OrgUi(panel, { panel.note = ""; pages = ArrayList(pages + it) }) { done, work ->
            // O sinal muda no próprio toque, antes da corrotina: dois toques não criam dois grupos.
            if (!sending) {
                sending = true
                val origin = pages.last()
                scope.launch {
                    try { if (panel.act(work) && pages.last() == origin) done() }
                    finally {
                        sending = false
                        // O código recém-criado só existe nesta página, que não depende de nova leitura.
                        if (!origin.startsWith("invite/")) revision++
                    }
                }
            }
        }
    }
    val pop: () -> Unit = { if (pages.size > 1) pages = ArrayList(pages.dropLast(1)) }
    BackHandler { back() }
    LaunchedEffect(panel, page, revision) { panel.load(group) }

    val detail = panel.detail?.takeIf { it.id == group }
    val missing = panel.groups == null || group != null && detail == null
    Column(Modifier.fillMaxSize()) {
        Top(when (kind) {
            "home" -> "Organizações"; "new" -> if (group == null) "Criar organização" else "Criar subgrupo"; "join" -> "Usar convite"
            "group" -> detail?.name ?: "Grupo"; "invite" -> "Convidar"; else -> "Participante"
        }) { back() }
        if (panel.busy || sending) LinearProgressIndicator(Modifier.fillMaxWidth())
        listOf(panel.note, panel.error).filter { it.isNotEmpty() }.distinct().forEach {
            Label(it, 14, lilac, lines = 5, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (panel.error.isNotEmpty()) TextButton({ revision++ }, Modifier.padding(horizontal = 8.dp), enabled = !panel.busy) { Text("Tentar de novo") }
        key(page) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 28.dp + LocalPlayerInset.current)) {
                when {
                    panel.linked == false -> {
                        OrgNote("Vincule este aparelho a um perfil da Conta Ouvira para participar de organizações. Os grupos locais continuam em Perfis e grupos.")
                        OrgSubmit("Vincular aparelho", true, onLink)
                    }
                    missing -> if (panel.error.isEmpty()) OrgNote("Carregando…")
                    kind == "home" -> OrgHome(ui)
                    kind == "join" -> OrgJoin(ui, pop)
                    kind == "new" -> OrgNew(ui, detail, pop)
                    detail == null -> Unit
                    kind == "group" -> OrgGroupPage(ui, detail, pop)
                    kind == "invite" -> OrgInviteForm(ui, detail)
                    else -> OrgMemberForm(ui, detail, key.substringAfter('|', ""), pop)
                }
            }
        }
    }
}

private fun orgUntil(at: Long?) = if (at == null) "" else "até " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))
private fun orgLine(vararg parts: String?) = parts.filterNot { it.isNullOrEmpty() }.joinToString(" · ")

@Composable private fun OrgHeading(text: String) = Label(text, 14, lilac, FontWeight.Bold, Modifier.padding(start = 20.dp, top = 20.dp, bottom = 6.dp))
@Composable private fun OrgNote(text: String) = Label(text, 14, muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp), lines = 8)
@Composable private fun OrgSubmit(text: String, enabled: Boolean, click: () -> Unit) =
    Button(click, Modifier.padding(20.dp).fillMaxWidth().heightIn(min = 52.dp), enabled = enabled) { Text(text) }
@Composable private fun OrgField(value: String, label: String, change: (String) -> Unit) =
    OutlinedTextField(value, change, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), singleLine = true, label = { Text(label) })

/** Linha apenas informativa: sem toque, para não prometer uma ação a leitores de tela nem ao controle da TV. */
@Composable private fun OrgInfo(icon: ImageVector, title: String, summary: String, tail: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 13.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        Icon(icon, null, tint = muted)
        Column(Modifier.weight(1f)) { Label(title, 16, weight = FontWeight.SemiBold, lines = 2); Label(summary, 13, muted, lines = 3) }
        tail()
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun <T> OrgChoice(label: String, options: List<Pair<T, String>>, value: T, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { open = it }, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        OutlinedTextField(options.firstOrNull { it.first == value }?.second.orEmpty(), {}, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            readOnly = true, singleLine = true, label = { Text(label) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) })
        ExposedDropdownMenu(open, { open = false }) {
            options.forEach { (id, name) -> DropdownMenuItem({ Text(name) }, { open = false; pick(id) }) }
        }
    }
}

@Composable private fun OrgAsk(title: String, text: String, yes: String, no: () -> Unit, confirm: () -> Unit) =
    AlertDialog(no, { TextButton({ no(); confirm() }) { Text(yes) } }, dismissButton = { TextButton(no) { Text("Cancelar") } },
        title = { Text(title) }, text = { Text(text) })

@Composable private fun OrgHome(ui: OrgUi) {
    val groups = ui.panel.groups.orEmpty()
    if (groups.isEmpty()) OrgNote("Este perfil ainda não participa de nenhuma organização.")
    orgTree(groups).forEach { (group, level) ->
        Box(Modifier.padding(start = (minOf(level, 4) * 16).dp)) {
            ItemRow(if (level == 0) I.Groups else I.AccountTree, group.name, orgLine(group.role?.label ?: "Gerencia pelo grupo superior",
                if (group.members == 1) "1 participante" else "${group.members} participantes", orgUntil(group.until))) { ui.go("group/${group.id}") }
        }
    }
    ItemRow(I.GroupAdd, "Criar organização", highlight = true) { ui.go("new/") }
    ItemRow(I.VpnKey, "Usar convite", "Entrar com o perfil vinculado a este aparelho") { ui.go("join") }
}

@Composable private fun OrgNew(ui: OrgUi, parent: OrgDetail?, done: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    if (parent != null) OrgNote("Subgrupo de ${parent.name}. As restrições de ${parent.name} continuam valendo nele, e quem é proprietário dos níveis superiores também o gerencia.")
    OrgField(name, "Nome") { name = it.take(64) }
    OrgNote("Use um nome sem links nem e-mails.")
    OrgSubmit("Criar", name.isNotBlank() && !ui.panel.busy) { ui.run(done) { it.create(name, parent?.id); "Grupo ${name.trim()} criado." } }
}

@Composable private fun OrgJoin(ui: OrgUi, done: () -> Unit) {
    var raw by rememberSaveable { mutableStateOf("") }
    val code = orgCode(raw)
    OrgNote("Os participantes do grupo verão o nome do seu perfil. Sua biblioteca não é compartilhada ao entrar.")
    OrgField(raw, "Código do convite") { raw = it.take(80) }
    OrgNote("O código tem 32 caracteres e pode ter sido usado, vencido ou revogado por quem convidou.")
    OrgSubmit("Entrar no grupo", code != null && !ui.panel.busy) { if (code != null) ui.run(done) { "Você entrou em ${it.accept(code)}." } }
}

@Composable private fun OrgGroupPage(ui: OrgUi, group: OrgDetail, done: () -> Unit) {
    var ask by remember { mutableStateOf("") }
    val me = group.members.firstOrNull { it.self }
    OrgNote(orgLine(group.role?.let { "Sua função: ${it.label}" } ?: "Você gerencia pelo grupo superior", group.parent?.let { "em $it" }))

    OrgHeading("Participantes")
    group.members.forEach { m ->
        val summary = orgLine(m.role.label, if (m.self) "você" else null, if (m.expired) "vencido" else orgUntil(m.until))
        if (m.editable) ItemRow(I.Person, m.name, summary) { ui.go("member/${group.id}|${m.profile}") } else OrgInfo(I.Person, m.name, summary)
    }
    if (group.canInvite) {
        OrgHeading("Convites abertos")
        if (group.invites.isEmpty()) OrgNote("Nenhum convite aberto.")
        group.invites.forEach { invite ->
            OrgInfo(I.VpnKey, invite.role.label, orgLine("${invite.used} de ${invite.uses} usado(s)", orgUntil(invite.until))) {
                TextButton({ ask = invite.id }, enabled = !ui.panel.busy) { Text("Revogar") }
            }
        }
        ItemRow(I.PersonAdd, "Convidar", highlight = true) { ui.go("invite/${group.id}") }
    }

    val below = ui.panel.groups.orEmpty().filter { it.parent == group.id }
    if (below.isNotEmpty() || group.canSubgroup) OrgHeading("Subgrupos")
    below.forEach { child -> ItemRow(I.AccountTree, child.name, child.role?.label ?: "Gerencia pelo grupo superior") { ui.go("group/${child.id}") } }
    if (group.canSubgroup) ItemRow(I.Add, "Criar subgrupo", highlight = true) { ui.go("new/${group.id}") }

    if (group.canLeave || group.canDelete) OrgHeading("Grupo")
    if (group.canLeave) ItemRow(Icons.AutoMirrored.Rounded.ExitToApp, "Sair do grupo") { ask = "leave" }
    if (group.canDelete) ItemRow(I.DeleteOutline, "Excluir grupo") { ask = "delete" }
    when (ask) {
        "" -> Unit
        "leave" -> OrgAsk("Sair de ${group.name}?", "Para voltar, você precisará de outro convite. Os subgrupos de que você participa não mudam.", "Sair", { ask = "" }) {
            if (me != null) ui.run(done) { it.remove(group.id, me.profile); "Você saiu de ${group.name}." }
        }
        "delete" -> OrgAsk("Excluir ${group.name}?", "Participantes, regras e convites serão removidos para todos. Não é possível desfazer.", "Excluir", { ask = "" }) {
            ui.run(done) { it.delete(group.id); "Grupo ${group.name} excluído." }
        }
        else -> { val id = ask; OrgAsk("Revogar convite?", "O código deixa de funcionar. Quem já entrou continua no grupo.", "Revogar", { ask = "" }) {
            ui.run({}) { it.uninvite(id); "Convite revogado." }
        } }
    }
}

@Composable private fun OrgInviteForm(ui: OrgUi, group: OrgDetail) {
    val context = LocalContext.current
    var role by rememberSaveable { mutableStateOf(if (Role.MEMBER in group.grantable) Role.MEMBER else Role.GUEST) }
    var days by rememberSaveable { mutableIntStateOf(1) }
    var uses by rememberSaveable { mutableIntStateOf(1) }
    // O código dá acesso ao grupo: fica só na memória, nunca no estado salvo.
    var code by remember { mutableStateOf("") }
    if (code.isNotEmpty()) {
        SelectionContainer { Label(code.chunked(4).joinToString("-"), 22, lilac, FontWeight.Bold, Modifier.padding(20.dp), lines = 4) }
        OrgNote("Guarde ou envie agora: o código não será mostrado de novo. Quem o receber pode entrar como ${role.label} em ${group.name}.")
        OrgSubmit("Compartilhar código", true) {
            val text = "Convite para ${group.name} no Ouvira. Abra Organizações, Usar convite, e informe o código:\n$code"
            try {
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Compartilhar convite"))
            } catch (_: ActivityNotFoundException) { ui.panel.note = "Nenhum aplicativo disponível para compartilhar. Copie o código." }
        }
        return
    }
    if (!group.canInvite || group.grantable.isEmpty()) { OrgNote("Seu perfil não pode convidar para este grupo."); return }
    OrgChoice("Função", group.grantable.map { it to it.label }, role) { role = it }
    OrgNote(role.actions.joinToString { it.label })
    OrgChoice("Prazo", listOf(1 to "1 dia", 7 to "7 dias", 30 to "30 dias"), days) { days = it }
    OrgChoice("Quantas pessoas", listOf(1 to "1 pessoa", 5 to "Até 5 pessoas", 20 to "Até 20 pessoas"), uses) { uses = it }
    OrgSubmit("Criar convite", !ui.panel.busy) { ui.run({}) { code = it.invite(group.id, role, days, uses); "Convite criado." } }
}

@Composable private fun OrgMemberForm(ui: OrgUi, group: OrgDetail, profile: String, done: () -> Unit) {
    val person = group.members.firstOrNull { it.profile == profile }
    if (person == null || !person.editable) { OrgNote("Seu perfil não pode alterar este participante."); return }
    // `null` mantém o prazo; um vínculo vencido precisa de um novo.
    val terms: List<Pair<Int?, String>> = listOfNotNull(if (person.expired) null else (null to (if (person.until == null) "Manter sem prazo" else "Manter ${orgUntil(person.until)}")),
        if (person.until == null) null else 0 to "Sem prazo", 7 to "7 dias", 30 to "30 dias", 365 to "1 ano")
    // O proprietário de um subgrupo não pode ser escolhido de novo, só rebaixado.
    var role by rememberSaveable { mutableStateOf(if (person.role in group.grantable) person.role else group.grantable.last()) }
    var days by rememberSaveable { mutableStateOf(terms.first().first) }
    var deep by rememberSaveable { mutableStateOf(true) }
    var ask by remember { mutableStateOf(false) }
    val below = group.authority == Role.OWNER && ui.panel.groups.orEmpty().any { it.parent == group.id }
    OrgNote(orgLine(person.name, person.role.label, if (person.expired) "vencido" else orgUntil(person.until)))
    OrgChoice("Função", group.grantable.map { it to it.label }, role) { role = it }
    OrgNote(role.actions.joinToString { it.label })
    OrgChoice("Prazo", terms, days) { days = it }
    OrgSubmit("Salvar", !ui.panel.busy) { ui.run(done) { it.role(group.id, profile, role, days); "${person.name} agora é ${role.label} em ${group.name}." } }

    OrgHeading("Remover do grupo")
    if (below) ItemRow(I.AccountTree, "Remover também dos subgrupos", "Inclui todos os níveis abaixo de ${group.name}", tail = { Switch(deep, null) }) { deep = !deep }
    TextButton({ ask = true }, Modifier.padding(horizontal = 20.dp).fillMaxWidth(), enabled = !ui.panel.busy) { Text("Remover participante", color = MaterialTheme.colorScheme.error) }
    if (ask) OrgAsk("Remover ${person.name}?", if (below && deep) "A pessoa perde o acesso a ${group.name} e a todos os subgrupos. Os convites que ela criou deixam de valer."
        else "A pessoa perde o acesso a ${group.name}. Os convites que ela criou aqui deixam de valer.", "Remover", { ask = false }) {
        ui.run(done) { it.remove(group.id, profile, below && deep); "${person.name} não participa mais de ${group.name}." }
    }
}
