package app.ouvira

import android.util.AtomicFile
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal data class CollectionPending(val body: CollectionPayload?, val base: Long, val op: String = syncId(),
    val conflictVersion: Long? = null) {
    init {
        op.syncUuid()
        require(base >= 0 && (base > 0 || body != null))
        require(conflictVersion == null || conflictVersion >= 0)
    }

    fun retryAgainstLatest() = copy(base = requireNotNull(conflictVersion), op = syncId(), conflictVersion = null)
}

internal data class CollectionLocalState(val version: Long = 0, val pending: CollectionPending? = null)
internal data class CollectionSnapshot(val version: Long, val body: CollectionPayload?)
internal data class CollectionPreview(val kind: CollectionKind, val snapshot: CollectionSnapshot, val matches: CollectionMatches?)

internal data class CollectionPanel(val linked: Boolean, val states: Map<CollectionKind, CollectionLocalState> = emptyMap(),
    val preview: CollectionPreview? = null, val message: String = "", val link: Pair<String, String>? = null)

internal sealed interface CollectionAction {
    data object Open : CollectionAction
    data class Send(val kind: CollectionKind) : CollectionAction
    data class Receive(val kind: CollectionKind) : CollectionAction
    data class Apply(val preview: CollectionPreview) : CollectionAction
    data class Remove(val preview: CollectionPreview) : CollectionAction
    data class Retry(val kind: CollectionKind, val pending: CollectionPending) : CollectionAction
    data class Replace(val kind: CollectionKind, val pending: CollectionPending) : CollectionAction
    data class Discard(val kind: CollectionKind, val pending: CollectionPending) : CollectionAction
}

// The private journal stores only the exact confirmed operation and its receipt. Reopening
// the screen during an outage must not assign a new operation ID or send data in the background.
private class CollectionJournal(directory: File, localId: String, cloud: LinkedCloud) {
    private val root = File(directory, "collection/$localId/${cloud.profile.syncUuid()}/${cloud.device.syncUuid()}")

    private fun file(kind: CollectionKind) = AtomicFile(File(root, "${kind.wire}.json"))

    fun read(kind: CollectionKind): CollectionLocalState {
        val bytes = try { file(kind).readFully() } catch (_: FileNotFoundException) { return CollectionLocalState() }
        val row = JSONObject(bytes.toString(Charsets.UTF_8))
        val pending = row.optJSONObject("pending")?.let { p ->
            CollectionPending(p.optJSONObject("body")?.let { CollectionPayload.parse(kind, it) }, p.number("base"),
                p.get("op") as String, if (p.isNull("conflict")) null else p.number("conflict"))
        }
        return CollectionLocalState(row.number("version"), pending)
    }

    fun write(kind: CollectionKind, state: CollectionLocalState) {
        val pending = state.pending?.let {
            JSONObject().put("base", it.base).put("op", it.op).put("conflict", it.conflictVersion ?: JSONObject.NULL)
                .put("body", it.body?.json() ?: JSONObject.NULL)
        }
        val bytes = JSONObject().put("version", state.version).put("pending", pending ?: JSONObject.NULL)
            .toString().toByteArray(Charsets.UTF_8)
        val file = file(kind)
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            // Verify that the published journal matches after AtomicFile's final rename.
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        check(file.readFully().contentEquals(bytes))
    }
}

internal class CollectionCenter(private val vm: LibraryModel) {
    companion object { private val mutex = Mutex() }

    private val app = vm.app
    private val local = app.profiles.active
    private var identity: Pair<String, String>? = null
    private var preview: CollectionPreview? = null

    suspend fun perform(action: CollectionAction): CollectionPanel = withContext(Dispatchers.IO) {
        mutex.withLock {
            var journal: CollectionJournal? = null
            try {
                check(local === app.profiles.active)
                val cloud = linkedCloud(vm) ?: run {
                    identity = null
                    preview = null
                    return@withLock CollectionPanel(linked = false)
                }
                val link = cloud.profile to cloud.device
                val changed = identity != link
                if (changed) preview = null
                identity = link
                journal = CollectionJournal(app.noBackupFilesDir, local.id, cloud)
                val message = if (changed && action != CollectionAction.Open) "O vínculo mudou. Confirme a operação novamente."
                    else execute(action, cloud, journal)
                panel(journal, message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudFailure) {
                preview = null
                panel(journal, e.explanation)
            } catch (_: IllegalArgumentException) {
                panel(journal, "Confira o limite de itens, os nomes e as faixas disponíveis. Alguns textos contêm dados que não podem ser sincronizados.")
            } catch (_: Exception) {
                preview = null
                panel(journal, "Não foi possível concluir a operação. Confira a conexão e o vínculo deste aparelho.")
            }
        }
    }

    private fun panel(journal: CollectionJournal?, message: String): CollectionPanel {
        val states = if (journal == null) emptyMap() else CollectionKind.entries.mapNotNull { kind ->
            runCatching { kind to journal.read(kind) }.getOrNull()
        }.toMap()
        return CollectionPanel(journal != null, states, preview, message, identity)
    }

    private suspend fun execute(action: CollectionAction, cloud: LinkedCloud, journal: CollectionJournal): String = when (action) {
        CollectionAction.Open -> ""
        is CollectionAction.Send -> {
            val kind = action.kind
            val state = journal.read(kind)
            check(state.pending == null)
            val body = localTransaction { index ->
                CollectionPayload.from(kind, index, if (kind == CollectionKind.PLAYLISTS) vm.dao.lists().first() else emptyList())
            }
            require(body.json().toString().toByteArray(Charsets.UTF_8).size <= COLLECTION_SEND_BYTES)
            send(cloud, journal, kind, state.copy(pending = CollectionPending(body, state.version)))
        }
        is CollectionAction.Receive -> {
            preview = null
            val result = review(cloud, action.kind)
            preview = result
            if (result.snapshot.body == null) "Nenhuma publicação deste tipo na conta." else ""
        }
        is CollectionAction.Apply -> apply(cloud, action.preview)
        is CollectionAction.Remove -> {
            check(preview == action.preview && action.preview.snapshot.body != null)
            val kind = action.preview.kind
            val state = journal.read(kind)
            check(state.pending == null)
            send(cloud, journal, kind, state.copy(pending = CollectionPending(null, action.preview.snapshot.version)))
        }
        is CollectionAction.Retry -> {
            val state = journal.read(action.kind)
            check(state.pending == action.pending && action.pending.conflictVersion == null)
            send(cloud, journal, action.kind, state)
        }
        is CollectionAction.Replace -> {
            val state = journal.read(action.kind)
            check(state.pending == action.pending)
            send(cloud, journal, action.kind, state.copy(pending = action.pending.retryAgainstLatest()))
        }
        is CollectionAction.Discard -> {
            val state = journal.read(action.kind)
            check(state.pending == action.pending)
            journal.write(action.kind, state.copy(pending = null))
            "Tentativas pendentes descartadas."
        }
    }

    private suspend fun send(cloud: LinkedCloud, journal: CollectionJournal, kind: CollectionKind, state: CollectionLocalState): String {
        val pending = requireNotNull(state.pending)
        check(pending.body == null || pending.body.kind == kind)
        journal.write(kind, state)
        if (preview?.kind == kind) preview = null
        val reply = cloud.call("collection_push", JSONObject().put("p_kind", kind.wire).put("p_op", pending.op)
            .put("p_base", pending.base).put("p_body", pending.body?.json() ?: JSONObject.NULL))
        check(reply.get("kind") == kind.wire)
        val version = reply.number("version")
        return when (reply.get("status")) {
            "applied" -> {
                check(version > 0 && version >= pending.base)
                journal.write(kind, CollectionLocalState(version))
                if (pending.body == null) "Publicação removida da conta." else "${kind.label} enviados para a conta."
            }
            "conflict" -> {
                journal.write(kind, state.copy(pending = pending.copy(conflictVersion = version)))
                "A versão da conta mudou. Revise a publicação e escolha o que fazer com o envio pendente."
            }
            else -> error("Recibo de coleção inválido")
        }
    }

    private suspend fun snapshot(cloud: LinkedCloud, kind: CollectionKind): CollectionSnapshot {
        val reply = cloud.call("collection_pull", JSONObject().put("p_kind", kind.wire))
        check(reply.get("kind") == kind.wire && reply.has("body"))
        val version = reply.number("version")
        val body = if (reply.isNull("body")) null else CollectionPayload.parse(kind, reply.getJSONObject("body"))
        check(version > 0 || body == null)
        return CollectionSnapshot(version, body)
    }

    private suspend fun review(cloud: LinkedCloud, kind: CollectionKind): CollectionPreview {
        val snapshot = snapshot(cloud, kind)
        val matches = snapshot.body?.let { body -> localTransaction { matchCollection(body, it) } }
        return CollectionPreview(kind, snapshot, matches)
    }

    private suspend fun apply(cloud: LinkedCloud, target: CollectionPreview): String {
        check(preview == target && target.kind != CollectionKind.LIBRARY)
        val current = snapshot(cloud, target.kind)
        return localTransaction { index ->
            val body = current.body
            val matches = body?.let { matchCollection(it, index) }
            preview = CollectionPreview(target.kind, current, matches)
            if (current != target.snapshot || matches != target.matches || body == null || matches == null) {
                return@localTransaction "A publicação ou a biblioteca mudou. Revise as correspondências antes de aplicar."
            }
            val changed = when (body) {
                is CollectionPayload.Playlists -> copyPlaylists(body, matches, index)
                is CollectionPayload.References -> {
                    val ids = matches.ids.values.toSet().filter { index.byId[it]?.favorite == false }
                    ids.chunked(900).forEach { vm.dao.setFavorite(it, true) }
                    ids.size
                }
                is CollectionPayload.History -> mergeHistory(body, matches, index)
            }
            if (changed == 1) "1 item aplicado neste aparelho."
            else if (changed > 1) "$changed itens aplicados neste aparelho."
            else "A biblioteca deste aparelho já possui os itens disponíveis para aplicar."
        }
    }

    private suspend fun copyPlaylists(body: CollectionPayload.Playlists, matches: CollectionMatches, index: LibraryIndex): Int {
        val existing = vm.dao.lists().first().associate { mix ->
            mix.name to mix.ids.map { index.byId[it]?.id ?: it }
        }.toMutableMap()
        var copies = 0
        for (playlist in body.items) {
            val ids = matches.playlist(playlist) ?: continue
            val copy = collectionPlaylistCopy(playlist.name, ids, existing) ?: continue
            vm.dao.save(copy)
            existing[copy.name] = ids
            copies++
        }
        return copies
    }

    private suspend fun mergeHistory(body: CollectionPayload.History, matches: CollectionMatches, index: LibraryIndex): Int {
        var changed = 0
        val groups = body.items.groupBy { matches.ids[it.track] }
        for ((id, rows) in groups) {
            if (id == null) continue
            val original = requireNotNull(vm.dao.find(id))
            val projected = requireNotNull(index.byId[id])
            val summary = CollectionHistory(rows.first().track, rows.maxOf { it.plays }, rows.maxOf { it.playedAt })
            val merged = mergeCollectionHistory(summary, projected, original)
            if (merged != original) {
                vm.dao.save(merged)
                changed++
            }
        }
        return changed
    }

    private suspend fun <T> localTransaction(action: suspend (LibraryIndex) -> T): T = app.profiles.work.withLock {
        check(local === app.profiles.active)
        local.db.withTransaction { action(app.personalIndex()) }
    }
}
