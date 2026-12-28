package app.ouvira.access

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONArray
import org.json.JSONObject

/** Perfis mantidos por outra parte do app. Este pacote só lê. */
data class ProfileList(val active: String, val names: Map<String, String>) {
    fun name(id: String) = names[id] ?: "Perfil removido"
}

object Profiles {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("ouvira_profiles", Context.MODE_PRIVATE)
    private fun read(prefs: SharedPreferences): ProfileList {
        val names = runCatching {
            val json = JSONObject(prefs.getString("profiles", null) ?: """{"local":"Principal"}""")
            json.keys().asSequence().associateWith { json.getString(it) }
        }.getOrDefault(mapOf(PRINCIPAL to "Principal"))
        return ProfileList(prefs.getString("active", null) ?: PRINCIPAL, names)
    }
    fun read(context: Context) = read(prefs(context))
    fun watch(context: Context): Flow<ProfileList> = callbackFlow {
        val prefs = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(read(prefs)) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(read(prefs))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

/** Estado local em `ouvira_access`. Uma instância por processo, para as gravações não se atropelarem. */
class AccessStore internal constructor(private val prefs: SharedPreferences) {
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<AccessState> = mutable.asStateFlow()

    private fun load(): AccessState {
        val raw = runCatching { prefs.getString("state", null) }.getOrNull() ?: return AccessState()
        return runCatching { decodeAccess(raw) }.getOrElse { AccessState(damaged = true) }
    }

    /** Aplica a mudança e grava. Lança [AccessRefused] sem alterar nada quando ela não é permitida. */
    @Synchronized fun update(change: AccessState.() -> AccessState) {
        val old = mutable.value
        if (old.damaged) throw AccessRefused(AccessReason.DAMAGED.message)
        val next = old.change()
        if (next == old) return
        prefs.edit { putString("state", encodeAccess(next)) }
        mutable.value = next
    }

    /** Só para dados ilegíveis. Mantém o conteúdo anterior em `state_damaged`. */
    @Synchronized fun startOver() {
        if (!mutable.value.damaged) return
        val raw = runCatching { prefs.getString("state", null) }.getOrNull()
        prefs.edit { putString("state_damaged", raw); remove("state") }
        mutable.value = AccessState()
    }

    companion object {
        @Volatile private var shared: AccessStore? = null
        fun get(context: Context): AccessStore = shared ?: synchronized(this) {
            shared ?: AccessStore(context.applicationContext.getSharedPreferences("ouvira_access", Context.MODE_PRIVATE)).also { shared = it }
        }
    }
}

/** Ponto de integração com player, busca, downloads e Android Auto. Leitura em memória após o primeiro uso. */
object AccessGate {
    fun check(context: Context, request: AccessRequest, now: Long = System.currentTimeMillis()): AccessDecision =
        AccessStore.get(context).state.value.decide(request, now)

    /** Decide para o perfil ativo. Passe `Song.source` e `Song.id`; [group] nulo é a biblioteca pessoal. */
    fun check(context: Context, action: AccessAction, source: String, track: String, group: String? = null,
              playlist: String? = null, now: Long = System.currentTimeMillis()): AccessDecision =
        check(context, AccessRequest(Profiles.read(context).active, action, group, source, track, playlist), now)

    fun checkCopy(context: Context, request: AccessRequest, copy: SavedCopy, now: Long = System.currentTimeMillis()): AccessDecision =
        AccessStore.get(context).state.value.decideCopy(request, copy, now)
}

private const val FORMAT = 1

private fun obj(vararg fields: Pair<String, Any?>) = JSONObject().apply { fields.forEach { (key, value) -> if (value != null) put(key, value) } }
private fun <T> List<T>.json(item: (T) -> JSONObject) = JSONArray().also { array -> forEach { array.put(item(it)) } }
private fun JSONObject.text(key: String): String? = if (isNull(key)) null else getString(key)
private fun JSONObject.time(key: String): Long? = if (isNull(key)) null else getLong(key)
private fun <T> JSONObject.list(key: String, item: JSONObject.() -> T): List<T> =
    getJSONArray(key).let { array -> List(array.length()) { array.getJSONObject(it).item() } }

private fun AccessRequest.json() = obj("profile" to profile, "action" to action.name, "group" to group, "source" to source,
    "track" to track, "playlist" to playlist)
private fun JSONObject.request() = AccessRequest(getString("profile"), AccessAction.valueOf(getString("action")), text("group"),
    text("source"), text("track"), text("playlist"))

internal fun encodeAccess(s: AccessState): String = obj(
    "format" to FORMAT,
    "groups" to s.groups.json { obj("id" to it.id, "name" to it.name, "parent" to it.parent) },
    "members" to s.members.json { obj("group" to it.group, "profile" to it.profile, "role" to it.role.name, "until" to it.until) },
    "shares" to s.shares.json { obj("id" to it.id, "group" to it.group, "source" to it.source, "track" to it.track,
        "playlist" to it.playlist, "inherit" to it.inherit, "until" to it.until) },
    "rules" to s.rules.json { obj("id" to it.id, "group" to it.group, "action" to it.action.name, "effect" to it.effect.name,
        "profile" to it.profile, "playlist" to it.playlist, "track" to it.track, "source" to it.source,
        "inherit" to it.inherit, "from" to it.from, "until" to it.until) },
    "exceptions" to s.exceptions.json { obj("id" to it.id, "rule" to it.rule, "group" to it.group, "profile" to it.profile,
        "track" to it.track, "action" to it.action.name, "until" to it.until) },
    "blocks" to s.blocks.json { obj("id" to it.id, "source" to it.source, "group" to it.group, "profile" to it.profile,
        "action" to it.action?.name, "from" to it.from, "until" to it.until) },
    "approvals" to s.approvals.json { obj("id" to it.id, "request" to it.request.json(), "created" to it.created,
        "status" to it.status.name, "decidedBy" to it.decidedBy, "until" to it.until) },
    "invites" to s.invites.json { obj("id" to it.id, "codeHash" to it.codeHash, "group" to it.group, "role" to it.role.name,
        "by" to it.by, "until" to it.until, "maxUses" to it.maxUses, "usedBy" to JSONArray(it.usedBy), "revoked" to it.revoked) },
    "terms" to s.terms.json { obj("id" to it.id, "group" to it.group, "kind" to it.kind.name, "value" to it.value,
        "grace" to it.grace, "profile" to it.profile, "playlist" to it.playlist, "track" to it.track, "inherit" to it.inherit) },
    "audit" to s.audit.json { obj("at" to it.at, "actor" to it.actor, "group" to it.group, "what" to it.what) }
).toString()

/** Falha por inteiro em vez de descartar uma regra que não entende: perder um bloqueio liberaria acesso. */
internal fun decodeAccess(raw: String): AccessState = JSONObject(raw).run {
    require(getInt("format") == FORMAT)
    AccessState(
        groups = list("groups") { Group(getString("id"), getString("name"), text("parent")) },
        members = list("members") { Membership(getString("group"), getString("profile"), Role.valueOf(getString("role")), time("until")) },
        shares = list("shares") { Share(getString("id"), getString("group"), getString("source"), text("track"), text("playlist"),
            getBoolean("inherit"), time("until")) },
        rules = list("rules") { Rule(getString("id"), getString("group"), AccessAction.valueOf(getString("action")),
            Effect.valueOf(getString("effect")), text("profile"), text("playlist"), text("track"), text("source"),
            getBoolean("inherit"), time("from"), time("until")) },
        exceptions = list("exceptions") { RuleException(getString("id"), getString("rule"), getString("group"), getString("profile"),
            getString("track"), AccessAction.valueOf(getString("action")), time("until")) },
        blocks = list("blocks") { SourceBlock(getString("id"), getString("source"), text("group"), text("profile"),
            text("action")?.let(AccessAction::valueOf), time("from"), time("until")) },
        approvals = list("approvals") { Approval(getString("id"), getJSONObject("request").request(), getLong("created"),
            ApprovalStatus.valueOf(getString("status")), text("decidedBy"), time("until")) },
        invites = list("invites") { Invite(getString("id"), getString("codeHash"), getString("group"), Role.valueOf(getString("role")),
            getString("by"), getLong("until"), getInt("maxUses"),
            getJSONArray("usedBy").let { a -> List(a.length()) { a.getString(it) }.toSet() }, getBoolean("revoked")) },
        terms = list("terms") { CopyTerm(getString("id"), getString("group"), CopyKind.valueOf(getString("kind")), getLong("value"),
            time("grace"), text("profile"), text("playlist"), text("track"), getBoolean("inherit")) },
        audit = list("audit") { AuditEntry(getLong("at"), getString("actor"), text("group"), getString("what")) }
    )
}
