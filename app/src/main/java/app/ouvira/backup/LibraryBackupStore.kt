package app.ouvira

import android.net.Uri
import androidx.room.withTransaction
import app.ouvira.access.AccessAction
import app.ouvira.access.AccessRequest
import app.ouvira.access.AccessStore
import app.ouvira.access.decide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

internal data class LibraryBackupPreview(val backup: LibraryBackup, val plan: LibraryBackupPlan)

internal sealed interface LibraryBackupRestore {
    data class Applied(val plan: LibraryBackupPlan) : LibraryBackupRestore
    data class ReviewAgain(val preview: LibraryBackupPreview) : LibraryBackupRestore
}

internal class LibraryBackupStore(private val app: Ouvira, private val profile: ProfileLibrary) {
    private val access by lazy { AccessStore.get(app) }
    private val family by lazy { FamilyGate.store(app) }

    private fun checkProfile() = requireBackup(app.profiles.active === profile,
        "O perfil ativo mudou. Abra o backup novamente neste perfil.")

    private fun allowed(rows: List<Song>, exporting: Boolean): List<Song> {
        val now = System.currentTimeMillis()
        val policy = access.state.value
        val rules = family.rules(profile.id)
        val minute = if (rules.windows.isEmpty()) 0 else family.minute(now)
        val checkExportPolicy = exporting && (policy.damaged || policy.blocks.isNotEmpty())
        return rows.filter { song ->
            (!song.trashed || song.offline) && policy.permits(profile.id, song, now) &&
                rules.allows(song.id, minute, true) &&
                (!checkExportPolicy || policy.decide(AccessRequest(profile.id, AccessAction.EXPORT,
                    source = song.source, track = song.id), now).allowed)
        }
    }

    private fun checkAccess(rows: List<Song>, expected: List<Song>, exporting: Boolean) {
        checkProfile()
        requireBackup(allowed(rows, exporting) == expected, "O acesso às faixas mudou. Tente novamente.")
    }

    suspend fun preview(uri: Uri): LibraryBackupPreview = withContext(Dispatchers.IO) {
        checkProfile()
        val backup = app.contentResolver.openInputStream(uri)?.use(::readLibraryBackup) ?: throw IOException()
        preview(backup)
    }

    suspend fun preview(backup: LibraryBackup): LibraryBackupPreview =
        transaction { dao ->
            val rows = dao.visibleRows()
            val visible = allowed(rows, exporting = false)
            val plan = plan(dao, backup, visible)
            checkAccess(rows, visible, exporting = false)
            LibraryBackupPreview(backup, plan)
        }

    suspend fun restore(preview: LibraryBackupPreview, history: BackupHistory? = null): LibraryBackupRestore = transaction { dao ->
        val rows = dao.visibleRows()
        val visible = allowed(rows, exporting = false)
        val plan = plan(dao, preview.backup, visible)
        checkAccess(rows, visible, exporting = false)
        if (plan != preview.plan) {
            return@transaction LibraryBackupRestore.ReviewAgain(LibraryBackupPreview(preview.backup, plan))
        }
        plan.favorites.chunked(900).forEach { dao.setFavorite(it, true) }
        for (edit in plan.edits) {
            val tags = edit.tags
            requireBackup(dao.editTags(edit.id, tags.title, tags.artist, tags.album) == 1,
                "Uma faixa mudou antes de salvar a edição. Atualize a prévia.")
        }
        for (playlist in plan.playlists) dao.save(playlist)
        val savedAt = System.currentTimeMillis()
        for (session in plan.sessions) {
            val content = session.content
            val queue = Checkpoint(ids = content.ids, current = content.current, position = content.position,
                shuffle = false, repeat = 0)
            dao.saveSession(SavedSession(UUID.randomUUID().toString(), session.name, savedAt, queue))
        }
        checkAccess(rows, visible, exporting = false)
        history?.merge(dao,plan.matches)
        LibraryBackupRestore.Applied(plan)
    }

    suspend fun googleBackup(includeHistory:Boolean): ProfileBackup = transaction { dao ->
        check(!FamilyGate.isProtected(app,profile.id))
        val rows=dao.visibleRows()
        val visible=allowed(rows,exporting=true)
        val index=LibraryIndex(visible)
        val sessions=dao.sessions().first().filter { it.queue.localOnlyIds.isEmpty() }.toMutableList()
        for (named in MultiQueueStore(app,profile.id).read().queues) {
            if (!named.automatic && named.queue.localOnlyIds.isEmpty()) {
                sessions.add(SavedSession(named.id,named.name,named.savedAt,named.queue))
            }
        }
        dao.checkpoint()?.takeIf { it.ids.isNotEmpty() && it.localOnlyIds.isEmpty() }?.let {
            sessions.add(SavedSession("current","Fila do backup",0,it))
        }
        val export=prepareLibraryBackup(index,dao.lists().first(),sessions)
        val history=if(includeHistory) {
            check(profile.privacy.enabled)
            BackupHistory.capture(index,dao.listening().first())
        } else null
        val options=app.readOptionsFor(profile.id)
        checkAccess(rows,visible,exporting=true)
        ProfileBackup(export.backup,portableOptions(options),profile.sound.portableSound(),history,
            export.omittedPlaylists+export.omittedSessions,PortableDj.capture(index,DjPreferences(app,profile).read()))
    }

    suspend fun checkExport() {
        exportTo(null)
    }

    suspend fun export(uri: Uri): LibraryBackupExport = exportTo(uri)

    private suspend fun exportTo(uri: Uri?): LibraryBackupExport = withContext(Dispatchers.IO) {
        app.profiles.work.withLock {
            checkProfile()
            val dao = profile.db.dao()
            val (rows, visible, export) = profile.db.withTransaction {
                val rows = dao.visibleRows()
                val visible = allowed(rows, exporting = true)
                val export = prepareLibraryBackup(LibraryIndex(visible), dao.lists().first(), dao.sessions().first())
                Triple(rows, visible, export)
            }
            val json = encodeLibraryBackup(export.backup)
            checkAccess(rows, visible, exporting = true)
            if (uri != null) {
                val included = visible.mapTo(hashSetOf()) { it.id }
                app.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                    currentCoroutineContext().ensureActive()
                    val current = allowed(dao.visibleRows(), exporting = true).mapTo(hashSetOf()) { it.id }
                    requireBackup(current.containsAll(included), "O acesso às faixas mudou. Tente novamente.")
                    stream.write(json)
                } ?: throw IOException()
            }
            export
        }
    }

    private suspend fun plan(dao: LibraryDao, backup: LibraryBackup, rows: List<Song>): LibraryBackupPlan =
        planLibraryBackup(backup, LibraryIndex(rows), dao.lists().first(), dao.sessions().first())

    private suspend fun <T> transaction(block: suspend (LibraryDao) -> T): T = withContext(Dispatchers.IO) {
        app.profiles.work.withLock {
            checkProfile()
            profile.db.withTransaction { block(profile.db.dao()) }
        }
    }
}
