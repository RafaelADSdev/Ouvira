package app.ouvira

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ouvira.access.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.OffsetDateTime

/** `parent` só vem preenchido quando o grupo superior também é visível. `role` nulo: gerencia pelo nível superior. */
internal data class OrgGroup(val id: String, val name: String, val parent: String?, val role: Role?, val until: Long?, val members: Int)
internal data class OrgMember(val profile: String, val name: String, val role: Role, val until: Long?, val expired: Boolean, val self: Boolean, val editable: Boolean)
internal data class OrgInvite(val id: String, val role: Role, val until: Long, val used: Int, val uses: Int)

/** As permissões vêm do servidor e só decidem o que a tela oferece. Cada mudança é conferida lá outra vez. */
internal data class OrgDetail(val id: String, val name: String, val parent: String?, val role: Role?, val authority: Role,
    val canInvite: Boolean, val canPeople: Boolean, val canSubgroup: Boolean, val canLeave: Boolean, val canDelete: Boolean,
    val members: List<OrgMember>, val invites: List<OrgInvite>) {
    val grantable get() = Role.entries.filter { it < authority }
}

private fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)
private fun JSONObject.role(key: String) = text(key)?.let(Role::valueOf)
private fun JSONObject.moment(key: String) = text(key)?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() }
private fun <T> JSONArray.rows(read: (JSONObject) -> T) = List(length()) { read(getJSONObject(it)) }

/** Funções de 003_organizations.sql. O transporte acrescenta perfil, aparelho e sessão. */
internal class OrgLink(val profile: String, val device: String, private val call: suspend (String, JSONObject) -> JSONObject) {
    suspend fun list() = call("org_list", JSONObject()).getJSONArray("groups").rows {
        OrgGroup(it.getString("id"), it.getString("name"), it.text("parent"), it.role("role"), it.moment("until"), it.getInt("members"))
    }

    suspend fun group(id: String): OrgDetail {
        val row = call("org_group", JSONObject().put("p_group", id))
        val can = row.getJSONObject("can")
        check(row.getString("id") == id)
        return OrgDetail(id, row.getString("name"), row.text("parent"), row.role("role"), requireNotNull(row.role("authority")),
            can.getBoolean("invite"), can.getBoolean("members"), can.getBoolean("subgroup"), can.getBoolean("leave"), can.getBoolean("delete"),
            row.getJSONArray("members").rows {
                OrgMember(it.getString("profile"), it.getString("name"), requireNotNull(it.role("role")), it.moment("until"),
                    it.getBoolean("expired"), it.getBoolean("self"), it.getBoolean("editable"))
            },
            row.getJSONArray("invites").rows {
                OrgInvite(it.getString("id"), requireNotNull(it.role("role")), requireNotNull(it.moment("until")), it.getInt("used"), it.getInt("uses"))
            })
    }

    suspend fun create(name: String, parent: String?): String =
        call("org_create", JSONObject().put("p_name", name.trim()).put("p_parent", parent ?: JSONObject.NULL)).getString("id")

    suspend fun invite(group: String, role: Role, days: Int, uses: Int): String =
        call("org_invite", JSONObject().put("p_group", group).put("p_role", role.name).put("p_days", days).put("p_uses", uses))
            .getString("code").also { check(orgCode(it) != null) }

    suspend fun uninvite(id: String) = check(call("org_uninvite", JSONObject().put("p_invite", id)).getBoolean("revoked"))

    /** Devolve o nome do grupo. */
    suspend fun accept(code: String): String = call("org_accept", JSONObject().put("p_code", code)).getString("name")

    /** [days] nulo mantém o prazo atual e zero o retira. */
    suspend fun role(group: String, member: String, role: Role, days: Int?) = check(call("org_role", JSONObject().put("p_group", group)
        .put("p_member", member).put("p_role", role.name).put("p_days", days ?: JSONObject.NULL)).getString("role") == role.name)

    suspend fun remove(group: String, member: String, deep: Boolean = false): Int =
        call("org_remove", JSONObject().put("p_group", group).put("p_member", member).put("p_deep", deep)).getInt("removed")

    suspend fun delete(group: String) = check(call("org_delete", JSONObject().put("p_group", group)).getBoolean("deleted"))
}

/** Aceita o código agrupado, com espaços ou em maiúsculas. Nulo se estiver incompleto. */
internal fun orgCode(raw: String) = raw.filterNot { it.isWhitespace() || it == '-' }.lowercase().takeIf { Regex("[0-9a-f]{32}").matches(it) }

/** Cada grupo seguido dos seus subgrupos, com o nível de recuo. */
internal fun orgTree(groups: List<OrgGroup>): List<Pair<OrgGroup, Int>> {
    val below = groups.groupBy { it.parent }
    val ids = groups.map { it.id }.toSet()
    val seen = mutableSetOf<String>()
    return buildList {
        fun visit(group: OrgGroup, level: Int) {
            if (!seen.add(group.id)) return
            add(group to level)
            below[group.id].orEmpty().forEach { visit(it, level + 1) }
        }
        groups.filter { it.parent !in ids }.forEach { visit(it, 0) }
    }
}

internal fun orgFailure(e: Exception) = when (e) {
    is CloudFailure -> e.explanation
    is IOException -> "Conexão interrompida. Confira a situação do grupo antes de repetir."
    else -> "Não foi possível concluir. Atualize e tente novamente."
}

/** Estado da tela. Nada fica guardado no aparelho: sem resposta do servidor, não há grupo para mostrar. */
internal class OrgPanel(private val connect: suspend () -> OrgLink?) {
    private val lock = Mutex()
    private var owner: Pair<String, String>? = null
    var linked by mutableStateOf<Boolean?>(null); private set
    var groups by mutableStateOf<List<OrgGroup>?>(null); private set
    var detail by mutableStateOf<OrgDetail?>(null); private set
    var busy by mutableStateOf(false); private set
    /** Resultado da última ação. */
    var note by mutableStateOf("")
    /** Falha da última leitura. */
    var error by mutableStateOf(""); private set

    private suspend fun open(): OrgLink? {
        val link = connect()
        val now = link?.let { it.profile to it.device }
        if (now != owner) { groups = null; detail = null; owner = now }
        linked = link != null
        return link
    }

    suspend fun load(group: String?) = lock.withLock { read(group) }

    private suspend fun read(group: String?) {
        busy = true
        error = ""
        try {
            val link = open()
            if (link != null) {
                groups = link.list()
                detail = group?.let { link.group(it) }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Um acesso recusado não continua na tela. Numa queda de rede o conteúdo fica, e o servidor confere cada ação.
            if (e is CloudFailure || e !is IOException) { groups = null; detail = null }
            error = orgFailure(e)
        } finally { busy = false }
    }

    /** Recusa uma ação preparada para outra conta, perfil ou aparelho. */
    suspend fun act(work: suspend (OrgLink) -> String): Boolean = lock.withLock {
        busy = true
        note = ""
        try {
            val before = owner
            val link = open()
            when {
                link == null -> false
                owner != before -> { note = "A conta ou o perfil mudou. Confira antes de continuar."; false }
                else -> { note = work(link); true }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { note = orgFailure(e); false }
        finally { busy = false }
    }
}
