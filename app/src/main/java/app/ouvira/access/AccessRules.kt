package app.ouvira.access

/** Núcleo sem Android. Todos os instantes são epoch em milissegundos; `until` é exclusivo. */
enum class AccessAction(val label: String) {
    VIEW("Ver"), LISTEN("Ouvir"), OFFLINE("Guardar offline"), EXPORT("Exportar arquivo"),
    ADD_TRACK("Incluir faixas"), EDIT_PLAYLIST("Editar playlists"),
    INVITE("Convidar"), MANAGE_MEMBERS("Gerenciar participantes"), MANAGE_RULES("Gerenciar regras"),
    HOST_PARTY("Abrir festas"), MODERATE_PARTY("Moderar festas");

    /** Ações que tocam no conteúdo e por isso exigem uma origem compartilhada com o grupo. */
    val onTrack get() = this == VIEW || this == LISTEN || this == OFFLINE || this == EXPORT
    val administrative get() = this == INVITE || this == MANAGE_MEMBERS || this == MANAGE_RULES
}

enum class Role(val label: String, val rank: Int, val actions: Set<AccessAction>) {
    GUEST("Convidado", 0, setOf(AccessAction.VIEW, AccessAction.LISTEN)),
    MEMBER("Membro", 1, GUEST.actions + AccessAction.OFFLINE),
    COLLABORATOR("Colaborador", 2, MEMBER.actions + AccessAction.ADD_TRACK + AccessAction.EDIT_PLAYLIST),
    MODERATOR("Moderador", 3, COLLABORATOR.actions + AccessAction.MODERATE_PARTY),
    ADMIN("Administrador", 4, MODERATOR.actions + AccessAction.HOST_PARTY + AccessAction.INVITE +
        AccessAction.MANAGE_MEMBERS + AccessAction.MANAGE_RULES),
    OWNER("Proprietário", 5, AccessAction.entries.toSet())
}

enum class Effect(val label: String) { ALLOW("Permitir"), DENY("Bloquear"), APPROVAL("Exigir aprovação") }

data class Group(val id: String, val name: String, val parent: String? = null)
data class Membership(val group: String, val profile: String, val role: Role, val until: Long? = null)

/** Autorização da origem: sem ela, o vínculo com o grupo não dá acesso ao áudio. */
data class Share(val id: String, val group: String, val source: String, val track: String? = null,
                 val playlist: String? = null, val inherit: Boolean = false, val until: Long? = null)

/** Campos nulos valem para qualquer perfil, playlist, faixa ou origem. */
data class Rule(val id: String, val group: String, val action: AccessAction, val effect: Effect,
                val profile: String? = null, val playlist: String? = null, val track: String? = null,
                val source: String? = null, val inherit: Boolean = true,
                val from: Long? = null, val until: Long? = null)

/** Suspende somente [rule], para um perfil, uma faixa e uma ação, no grupo em que o pedido acontece. */
data class RuleException(val id: String, val rule: String, val group: String, val profile: String,
                         val track: String, val action: AccessAction, val until: Long? = null)

/**
 * Restrição da origem. Exceções de regra não a removem.
 * Com [group] nulo vale para o aparelho, inclusive na biblioteca pessoal. [action] nula bloqueia tudo.
 */
data class SourceBlock(val id: String, val source: String, val group: String? = null,
                       val profile: String? = null, val action: AccessAction? = null,
                       val from: Long? = null, val until: Long? = null)

enum class ApprovalStatus { PENDING, APPROVED, REFUSED }
data class Approval(val id: String, val request: AccessRequest, val created: Long,
                    val status: ApprovalStatus = ApprovalStatus.PENDING,
                    val decidedBy: String? = null, val until: Long? = null)

/** O código em si nunca é guardado, apenas o resumo SHA-256. */
data class Invite(val id: String, val codeHash: String, val group: String, val role: Role, val by: String,
                  val until: Long, val maxUses: Int = 1, val usedBy: Set<String> = emptySet(),
                  val revoked: Boolean = false)

enum class CopyKind(val label: String) {
    UNLIMITED("Sem vencimento"), RENEWABLE("Renovação automática"), FIXED("Data fixa"),
    AFTER_DOWNLOAD("Prazo após o download"), EVENT("Durante o evento")
}

/**
 * Validade da cópia interna. [value] é duração em RENEWABLE e AFTER_DOWNLOAD, e instante em FIXED e EVENT.
 * [grace] é a tolerância sem contato com a sessão, usada só em EVENT (nula = até o fim programado).
 */
data class CopyTerm(val id: String, val group: String, val kind: CopyKind, val value: Long = 0,
                    val grace: Long? = null, val profile: String? = null, val playlist: String? = null,
                    val track: String? = null, val inherit: Boolean = true)

data class AuditEntry(val at: Long, val actor: String, val group: String?, val what: String)

data class AccessState(
    val groups: List<Group> = emptyList(), val members: List<Membership> = emptyList(),
    val shares: List<Share> = emptyList(), val rules: List<Rule> = emptyList(),
    val exceptions: List<RuleException> = emptyList(), val blocks: List<SourceBlock> = emptyList(),
    val approvals: List<Approval> = emptyList(), val invites: List<Invite> = emptyList(),
    val terms: List<CopyTerm> = emptyList(), val audit: List<AuditEntry> = emptyList(),
    /** Os dados salvos não puderam ser lidos. Nada é liberado além da biblioteca do perfil principal. */
    val damaged: Boolean = false
)

/**
 * [group] nulo significa biblioteca pessoal. Quem chama deve preencher [playlist] quando a faixa for aberta
 * a partir de uma playlist do grupo, já conferindo que ela pertence à lista.
 */
data class AccessRequest(val profile: String, val action: AccessAction, val group: String? = null,
                         val source: String? = null, val track: String? = null, val playlist: String? = null)

enum class AccessStatus { ALLOWED, BLOCKED, NEEDS_APPROVAL }
enum class AccessReason(val message: String) {
    PERSONAL("Biblioteca pessoal"),
    GRANTED("Liberado pelo grupo"),
    NOT_MEMBER("Este perfil não participa do grupo ou o vínculo venceu."),
    INVALID_GROUP("O grupo não existe ou a hierarquia está inconsistente."),
    INCOMPLETE("Faltou informar a faixa ou a origem."),
    NOT_SHARED("Esta música não foi compartilhada com o grupo."),
    NO_PERMISSION("A função deste perfil não inclui esta ação."),
    RULE("Uma regra do grupo bloqueia esta ação."),
    SOURCE("A origem desta música está bloqueada para este perfil."),
    APPROVAL("Esta ação precisa de aprovação."),
    COPY_EXPIRED("A cópia guardada venceu."),
    DAMAGED("As permissões salvas não puderam ser lidas.")
}

/** [until] indica quando consultar de novo: a liberação não vale a partir desse instante. */
data class AccessDecision(val status: AccessStatus, val reason: AccessReason, val until: Long? = null,
                          val rule: String? = null) {
    val allowed get() = status == AccessStatus.ALLOWED
}

const val PRINCIPAL = "local"

internal fun active(from: Long?, until: Long?, now: Long) = (from == null || now >= from) && (until == null || now < until)
private fun earliest(values: Iterable<Long?>): Long? = values.filterNotNull().minOrNull()
/** Entre autorizações equivalentes vale a mais longa; nula é sem prazo. */
private fun latest(values: List<Long?>): Long? = if (values.any { it == null }) null else values.maxOfOrNull { it!! }

/** Do grupo pedido até a raiz. Nulo quando há ciclo ou um ancestral ausente. */
fun AccessState.path(group: String): List<Group>? {
    val found = LinkedHashMap<String, Group>()
    var next: String? = group
    while (next != null) {
        val id = next
        val item = groups.firstOrNull { it.id == id } ?: return null
        if (found.put(id, item) != null) return null
        next = item.parent
    }
    return found.values.toList()
}

fun AccessState.membership(profile: String, group: String, now: Long): Membership? =
    members.filter { it.profile == profile && it.group == group && active(null, it.until, now) }.maxByOrNull { it.role.rank }

private fun Rule.covers(r: AccessRequest) = action == r.action && (profile == null || profile == r.profile) &&
    (playlist == null || playlist == r.playlist) && (track == null || track == r.track) && (source == null || source == r.source)

private fun SourceBlock.covers(r: AccessRequest, path: Set<String>) = source == r.source &&
    (group == null || group in path) && (profile == null || profile == r.profile) && (action == null || action == r.action)

fun AccessState.decide(r: AccessRequest, now: Long): AccessDecision {
    fun blocked(reason: AccessReason, rule: String? = null, until: Long? = null) =
        AccessDecision(AccessStatus.BLOCKED, reason, until, rule)
    if (damaged && (r.group != null || r.profile != PRINCIPAL)) return blocked(AccessReason.DAMAGED)

    val path = if (r.group == null) emptyList() else path(r.group) ?: return blocked(AccessReason.INVALID_GROUP)
    val ids = path.mapTo(HashSet()) { it.id }
    val limits = mutableListOf<Long?>()

    // Sem origem não há como saber se ela está bloqueada, nem na biblioteca pessoal.
    if (r.action.onTrack && (r.track == null || r.source == null)) return blocked(AccessReason.INCOMPLETE)

    // A origem é avaliada primeiro e nenhuma exceção de regra a contorna.
    val blocks = blocks.filter { it.covers(r, ids) && (it.until == null || now < it.until) }
    blocks.firstOrNull { active(it.from, it.until, now) }?.let { return blocked(AccessReason.SOURCE, it.id, it.until) }
    limits += blocks.map { it.from }
    if (r.group == null) return AccessDecision(AccessStatus.ALLOWED, AccessReason.PERSONAL, earliest(limits))

    // Proprietário de um grupo superior administra os inferiores, mas não recebe acesso ao áudio deles.
    val member = membership(r.profile, r.group, now)
    val seats = listOfNotNull(member) + if (!r.action.administrative) emptyList() else
        path.drop(1).mapNotNull { membership(r.profile, it.id, now) }.filter { it.role == Role.OWNER }
    if (seats.isEmpty()) return blocked(AccessReason.NOT_MEMBER)

    if (r.action.onTrack) {
        val shared = shares.filter { s ->
            s.source == r.source && (s.track == null || s.track == r.track) && (s.playlist == null || s.playlist == r.playlist) &&
                (s.group == r.group || s.inherit && s.group in ids) && active(null, s.until, now)
        }
        if (shared.isEmpty()) return blocked(AccessReason.NOT_SHARED)
        limits += latest(shared.map { it.until })
    }

    val rules = rules.filter { it.covers(r) && (it.group == r.group || it.inherit && it.group in ids) &&
        (it.until == null || now < it.until) }
    val current = rules.filter { active(it.from, it.until, now) }

    // Um cargo ou uma regra de permissão autoriza. Regra de permissão sozinha ainda depende do vínculo.
    val grants = seats.filter { r.action in it.role.actions }.map { it.until } +
        if (member == null) emptyList() else current.filter { it.effect == Effect.ALLOW }.map { earliest(listOf(it.until, member.until)) }
    if (grants.isEmpty()) return blocked(AccessReason.NO_PERMISSION)
    limits += latest(grants)

    // Uma exceção precisa apontar para cada bloqueio. Os demais continuam valendo.
    fun waiver(rule: Rule) = exceptions.filter { e ->
        e.rule == rule.id && e.group == r.group && e.profile == r.profile && e.track == r.track &&
            e.action == r.action && active(null, e.until, now)
    }
    for (rule in rules.filter { it.effect == Effect.DENY }) {
        val waivers = waiver(rule)
        if (waivers.isNotEmpty()) limits += latest(waivers.map { it.until })?.let { maxOf(it, rule.from ?: it) }
        else if (rule in current) return blocked(AccessReason.RULE, rule.id, rule.until)
        else limits += rule.from
    }
    for (rule in rules.filter { it.effect == Effect.APPROVAL }) {
        val approved = approvals.filter { it.request == r && it.status == ApprovalStatus.APPROVED && active(null, it.until, now) }
        if (approved.isNotEmpty()) limits += latest(approved.map { it.until })?.let { maxOf(it, rule.from ?: it) }
        else if (rule in current) return AccessDecision(AccessStatus.NEEDS_APPROVAL, AccessReason.APPROVAL, rule.until, rule.id)
        else limits += rule.from
    }
    return AccessDecision(AccessStatus.ALLOWED, AccessReason.GRANTED, earliest(limits))
}

/** Dados da cópia interna mantidos por quem baixou. [confirmed] é o último contato que confirmou o acesso. */
data class SavedCopy(val downloaded: Long, val confirmed: Long)

/** Prazo da cópia, o menor entre todas as validades aplicáveis. Nulo quando não há vencimento. */
fun AccessState.copyDeadline(r: AccessRequest, copy: SavedCopy): Long? {
    val group = r.group ?: return null
    val ids = path(group)?.map { it.id } ?: return Long.MIN_VALUE
    return earliest(terms.filter { t ->
        (t.group == group || t.inherit && t.group in ids) && (t.profile == null || t.profile == r.profile) &&
            (t.playlist == null || t.playlist == r.playlist) && (t.track == null || t.track == r.track)
    }.map { t ->
        when (t.kind) {
            CopyKind.UNLIMITED -> null
            CopyKind.RENEWABLE -> copy.confirmed + t.value
            CopyKind.FIXED -> t.value
            CopyKind.AFTER_DOWNLOAD -> copy.downloaded + t.value
            CopyKind.EVENT -> if (t.grace == null) t.value else minOf(t.value, copy.confirmed + t.grace)
        }
    })
}

/** Reprodução de uma cópia interna: a permissão continua valendo e o prazo não venceu. */
fun AccessState.decideCopy(r: AccessRequest, copy: SavedCopy, now: Long): AccessDecision {
    val request = r.copy(action = AccessAction.OFFLINE)
    val decision = decide(request, now)
    if (!decision.allowed) return decision
    val deadline = copyDeadline(request, copy) ?: return decision
    if (now >= deadline) return AccessDecision(AccessStatus.BLOCKED, AccessReason.COPY_EXPIRED, null)
    return decision.copy(until = earliest(listOf(decision.until, deadline)))
}
