package app.ouvira.access

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/** Mudança recusada. A mensagem pode ser mostrada na tela. */
class AccessRefused(message: String) : Exception(message)

private fun refuse(message: String): Nothing = throw AccessRefused(message)
private fun newId() = UUID.randomUUID().toString()
private const val AUDIT_LIMIT = 300
private const val NO_POWER = "Este perfil não tem permissão para fazer essa mudança."

private fun AccessState.log(actor: String, group: String?, what: String, now: Long) =
    copy(audit = (audit + AuditEntry(now, actor, group, what)).takeLast(AUDIT_LIMIT))

fun AccessState.can(actor: String, group: String, action: AccessAction, now: Long) =
    decide(AccessRequest(actor, action, group), now).allowed

private fun AccessState.need(actor: String, group: String, action: AccessAction, now: Long) {
    if (!can(actor, group, action, now)) refuse(NO_POWER)
}

/** Maior função com poder neste grupo, contando o proprietário de um grupo superior. */
fun AccessState.authority(actor: String, group: String, now: Long): Role? {
    val path = path(group) ?: return null
    return (listOfNotNull(membership(actor, group, now)) +
        path.drop(1).mapNotNull { membership(actor, it.id, now) }.filter { it.role == Role.OWNER }).maxOfOrNull { it.role }
}

/** Só se concede ou altera uma função inferior à própria. */
private fun AccessState.outranks(actor: String, group: String, role: Role, now: Long) {
    val own = authority(actor, group, now) ?: refuse(NO_POWER)
    if (role.rank >= own.rank) refuse("Este perfil só pode atribuir ou alterar funções abaixo da própria.")
}

private fun validUntil(until: Long?, now: Long) { if (until != null && until <= now) refuse("O prazo precisa terminar no futuro.") }

fun AccessState.createGroup(actor: String, name: String, parent: String?, now: Long, id: String = newId()): AccessState {
    val clean = name.trim()
    if (clean.isEmpty() || clean.length > 64) refuse("Informe um nome com até 64 caracteres.")
    if (groups.any { it.id == id }) refuse("Este grupo já existe.")
    if (parent != null) need(actor, parent, AccessAction.MANAGE_MEMBERS, now)
    if (groups.any { it.parent == parent && it.name.equals(clean, true) && (parent != null || membership(actor, it.id, now) != null) })
        refuse("Já existe um grupo com esse nome.")
    return copy(groups = groups + Group(id, clean, parent), members = members + Membership(id, actor, Role.OWNER))
        .log(actor, id, "Criou o grupo", now)
}

fun AccessState.moveGroup(actor: String, group: String, parent: String?, now: Long): AccessState {
    if (membership(actor, group, now)?.role != Role.OWNER) refuse(NO_POWER)
    if (parent != null) {
        need(actor, parent, AccessAction.MANAGE_MEMBERS, now)
        if (path(parent)?.any { it.id == group } != false) refuse("Um grupo não pode ficar dentro dele mesmo.")
    }
    return copy(groups = groups.map { if (it.id == group) it.copy(parent = parent) else it })
        .log(actor, group, "Mudou a posição do grupo", now)
}

/** Remove o grupo e tudo que depende dele. Subgrupos precisam ser tratados antes. */
fun AccessState.deleteGroup(actor: String, group: String, now: Long): AccessState {
    if (authority(actor, group, now) != Role.OWNER) refuse(NO_POWER)
    if (groups.any { it.parent == group }) refuse("Exclua ou mova os subgrupos antes.")
    val gone = rules.filter { it.group == group }.mapTo(HashSet()) { it.id }
    return copy(groups = groups.filter { it.id != group }, members = members.filter { it.group != group },
        shares = shares.filter { it.group != group }, rules = rules.filter { it.group != group },
        exceptions = exceptions.filter { it.group != group && it.rule !in gone },
        blocks = blocks.filter { it.group != group }, approvals = approvals.filter { it.request.group != group },
        invites = invites.filter { it.group != group }, terms = terms.filter { it.group != group })
        .log(actor, group, "Excluiu o grupo", now)
}

fun AccessState.setMember(actor: String, group: String, profile: String, role: Role, until: Long?, now: Long): AccessState {
    need(actor, group, AccessAction.MANAGE_MEMBERS, now)
    validUntil(until, now)
    outranks(actor, group, role, now)
    // Um cargo vencido do alvo não protege nem impede a mudança.
    membership(profile, group, now)?.let { outranks(actor, group, it.role, now) }
    return copy(members = members.filterNot { it.group == group && it.profile == profile } + Membership(group, profile, role, until))
        .log(actor, group, "Definiu a função ${role.label}", now)
}

/** A própria pessoa pode sair. O último proprietário não pode deixar o grupo sem responsável. */
fun AccessState.removeMember(actor: String, group: String, profile: String, now: Long): AccessState {
    val target = members.firstOrNull { it.group == group && it.profile == profile } ?: refuse("Este perfil não participa do grupo.")
    if (actor != profile) {
        need(actor, group, AccessAction.MANAGE_MEMBERS, now)
        outranks(actor, group, target.role, now)
    } else if (target.role == Role.OWNER && members.none { it.group == group && it.profile != profile && it.role == Role.OWNER && it.until == null })
        refuse("O grupo precisa de um proprietário. Exclua o grupo se não for mais usá-lo.")
    return copy(members = members - target,
        rules = rules.filterNot { it.group == group && it.profile == profile && it.effect == Effect.ALLOW },
        exceptions = exceptions.filterNot { it.group == group && it.profile == profile },
        approvals = approvals.filterNot { it.request.group == group && it.request.profile == profile })
        .log(actor, group, if (actor == profile) "Saiu do grupo" else "Removeu um participante", now)
}

fun AccessState.share(actor: String, group: String, source: String, now: Long, track: String? = null, playlist: String? = null,
                      inherit: Boolean = false, until: Long? = null, id: String = newId()): AccessState {
    need(actor, group, AccessAction.ADD_TRACK, now)
    validUntil(until, now)
    val item = Share(id, group, source, track, playlist, inherit, until)
    if (shares.any { it.copy(id = id) == item }) return this
    return copy(shares = shares + item).log(actor, group, "Compartilhou músicas", now)
}

fun AccessState.unshare(actor: String, id: String, now: Long): AccessState {
    val item = shares.firstOrNull { it.id == id } ?: return this
    need(actor, item.group, AccessAction.MANAGE_RULES, now)
    return copy(shares = shares - item).log(actor, item.group, "Deixou de compartilhar músicas", now)
}

fun AccessState.addRule(actor: String, rule: Rule, now: Long): AccessState {
    need(actor, rule.group, AccessAction.MANAGE_RULES, now)
    validUntil(rule.until, now)
    if (rule.from != null && rule.until != null && rule.from >= rule.until) refuse("O início precisa vir antes do fim.")
    if (rules.any { it.id == rule.id }) refuse("Esta regra já existe.")
    // Quem delega só repassa o que possui.
    if (rule.effect == Effect.ALLOW && rule.action !in (authority(actor, rule.group, now)?.actions ?: emptySet()))
        refuse("Este perfil não pode liberar uma ação que não possui.")
    // Administradores não bloqueiam as ações administrativas do proprietário.
    if (rule.effect != Effect.ALLOW && rule.action.administrative && authority(actor, rule.group, now) != Role.OWNER) refuse(NO_POWER)
    // Nem o proprietário pode perder o caminho para desfazer a regra.
    if (rule.effect != Effect.ALLOW && rule.action == AccessAction.MANAGE_RULES && (rule.profile == null || rule.profile == actor))
        refuse("Escolha outro participante. Essa regra impediria você de gerenciar o grupo.")
    return copy(rules = rules + rule).log(actor, rule.group, "${rule.effect.label}: ${rule.action.label}", now)
}

fun AccessState.removeRule(actor: String, id: String, now: Long): AccessState {
    val rule = rules.firstOrNull { it.id == id } ?: return this
    need(actor, rule.group, AccessAction.MANAGE_RULES, now)
    if (rule.action.administrative && authority(actor, rule.group, now) != Role.OWNER) refuse(NO_POWER)
    return copy(rules = rules - rule, exceptions = exceptions.filter { it.rule != id })
        .log(actor, rule.group, "Removeu a regra ${rule.action.label}", now)
}

/** Quem controla a regra é quem pode abrir a exceção, mesmo que ela valha em um subgrupo. */
fun AccessState.addException(actor: String, rule: String, group: String, profile: String, track: String,
                             until: Long?, now: Long, id: String = newId()): AccessState {
    val target = rules.firstOrNull { it.id == rule } ?: refuse("A regra não existe mais.")
    if (target.effect == Effect.ALLOW) refuse("Só é possível abrir exceção para uma restrição.")
    need(actor, target.group, AccessAction.MANAGE_RULES, now)
    validUntil(until, now)
    if (path(group)?.any { it.id == target.group } != true || group != target.group && !target.inherit)
        refuse("Esta regra não vale no grupo escolhido.")
    if (target.profile != null && target.profile != profile || target.track != null && target.track != track)
        refuse("A regra não alcança esse perfil ou essa faixa.")
    return copy(exceptions = exceptions.filterNot { it.rule == rule && it.group == group && it.profile == profile && it.track == track } +
        RuleException(id, rule, group, profile, track, target.action, until))
        .log(actor, group, "Abriu uma exceção: ${target.action.label}", now)
}

fun AccessState.removeException(actor: String, id: String, now: Long): AccessState {
    val item = exceptions.firstOrNull { it.id == id } ?: return this
    need(actor, rules.firstOrNull { it.id == item.rule }?.group ?: item.group, AccessAction.MANAGE_RULES, now)
    return copy(exceptions = exceptions - item).log(actor, item.group, "Removeu uma exceção", now)
}

/** Bloqueio sem grupo atinge a biblioteca pessoal do aparelho e só o perfil principal o controla. */
fun AccessState.addBlock(actor: String, block: SourceBlock, now: Long): AccessState {
    if (block.group == null) { if (actor != PRINCIPAL) refuse("Só o perfil principal pode bloquear origens no aparelho.") }
    else need(actor, block.group, AccessAction.MANAGE_RULES, now)
    if (block.group == null && (block.profile == null || block.profile == PRINCIPAL)) refuse("Escolha um perfil diferente do principal.")
    validUntil(block.until, now)
    if (block.from != null && block.until != null && block.from >= block.until) refuse("O início precisa vir antes do fim.")
    if (blocks.any { it.copy(id = block.id) == block }) return this
    return copy(blocks = blocks + block).log(actor, block.group, "Bloqueou uma origem", now)
}

fun AccessState.removeBlock(actor: String, id: String, now: Long): AccessState {
    val block = blocks.firstOrNull { it.id == id } ?: return this
    if (block.group == null) { if (actor != PRINCIPAL) refuse("Só o perfil principal pode desbloquear origens no aparelho.") }
    else need(actor, block.group, AccessAction.MANAGE_RULES, now)
    return copy(blocks = blocks - block).log(actor, block.group, "Desbloqueou uma origem", now)
}

fun AccessState.setTerm(actor: String, term: CopyTerm, now: Long): AccessState {
    need(actor, term.group, AccessAction.MANAGE_RULES, now)
    if (term.kind == CopyKind.FIXED || term.kind == CopyKind.EVENT) validUntil(term.value, now)
    else if (term.kind != CopyKind.UNLIMITED && term.value <= 0) refuse("Informe um prazo maior que zero.")
    fun CopyTerm.scope() = listOf(group, profile, playlist, track)
    return copy(terms = terms.filterNot { it.scope() == term.scope() } + term)
        .log(actor, term.group, "Validade das cópias: ${term.kind.label}", now)
}

/** Abre um pedido apenas quando a decisão atual realmente depende de aprovação. */
fun AccessState.askApproval(request: AccessRequest, now: Long, id: String = newId()): AccessState {
    if (approvals.any { it.request == request && it.status == ApprovalStatus.PENDING }) return this
    if (decide(request, now).status != AccessStatus.NEEDS_APPROVAL) refuse("Esta ação não está aguardando aprovação.")
    return copy(approvals = approvals + Approval(id, request, now))
        .log(request.profile, request.group, "Pediu aprovação: ${request.action.label}", now)
}

/** A execução deve chamar [decide] outra vez: aprovar não mantém vínculo ou cargo vencido. */
fun AccessState.decideApproval(actor: String, id: String, approve: Boolean, until: Long?, now: Long): AccessState {
    val item = approvals.firstOrNull { it.id == id } ?: refuse("O pedido não existe mais.")
    val group = item.request.group ?: refuse("O pedido não existe mais.")
    if (item.status != ApprovalStatus.PENDING) refuse("Este pedido já foi decidido.")
    need(actor, group, AccessAction.MANAGE_RULES, now)
    if (actor == item.request.profile && authority(actor, group, now) != Role.OWNER) refuse("Outra pessoa precisa aprovar este pedido.")
    validUntil(until, now)
    if (approve && decide(item.request, now).status == AccessStatus.BLOCKED) refuse("O perfil perdeu o acesso. O pedido não pode ser aprovado.")
    val done = item.copy(status = if (approve) ApprovalStatus.APPROVED else ApprovalStatus.REFUSED, decidedBy = actor, until = until)
    return copy(approvals = approvals.map { if (it.id == id) done else it })
        .log(actor, group, if (approve) "Aprovou um pedido" else "Recusou um pedido", now)
}

// Sem 0/O e 1/I para poder ser ditado.
private const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
fun newInviteCode(random: SecureRandom = SecureRandom()): String =
    (1..12).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

internal fun hashCode(code: String): String = MessageDigest.getInstance("SHA-256")
    .digest(code.uppercase().filter { it.isLetterOrDigit() }.toByteArray()).joinToString("") { "%02x".format(it) }

fun AccessState.createInvite(actor: String, group: String, role: Role, code: String, until: Long, now: Long,
                             maxUses: Int = 1, id: String = newId()): AccessState {
    need(actor, group, AccessAction.INVITE, now)
    outranks(actor, group, role, now)
    validUntil(until, now)
    if (maxUses !in 1..100) refuse("Informe de 1 a 100 usos.")
    if (invites.any { it.codeHash == hashCode(code) }) refuse("Gere outro código.")
    return copy(invites = invites + Invite(id, hashCode(code), group, role, actor, until, maxUses))
        .log(actor, group, "Criou um convite", now)
}

/** Revalida o convite e também os poderes atuais de quem convidou. Reenviar o mesmo aceite não muda nada. */
fun AccessState.acceptInvite(profile: String, code: String, now: Long): AccessState {
    val invalid = "Convite inválido, vencido ou já utilizado."
    val invite = invites.firstOrNull { it.codeHash == hashCode(code) } ?: refuse(invalid)
    val current = membership(profile, invite.group, now)
    if (current != null && profile in invite.usedBy) return this
    if (invite.revoked || now >= invite.until || invite.usedBy.size >= invite.maxUses || profile in invite.usedBy) refuse(invalid)
    if (!can(invite.by, invite.group, AccessAction.INVITE, now) ||
        invite.role.rank >= (authority(invite.by, invite.group, now)?.rank ?: -1)) refuse("Quem enviou o convite não tem mais permissão.")
    if (current != null) refuse("Este perfil já participa do grupo.")
    return copy(members = members.filterNot { it.group == invite.group && it.profile == profile } + Membership(invite.group, profile, invite.role),
        invites = invites.map { if (it.id == invite.id) it.copy(usedBy = it.usedBy + profile) else it })
        .log(profile, invite.group, "Entrou por convite", now)
}

fun AccessState.revokeInvite(actor: String, id: String, now: Long): AccessState {
    val invite = invites.firstOrNull { it.id == id } ?: return this
    need(actor, invite.group, AccessAction.INVITE, now)
    return copy(invites = invites.map { if (it.id == id) it.copy(revoked = true) else it }).log(actor, invite.group, "Revogou um convite", now)
}
