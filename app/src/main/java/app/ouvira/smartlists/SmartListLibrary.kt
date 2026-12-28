package app.ouvira

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.room.withTransaction
import app.ouvira.access.AccessState
import app.ouvira.access.AccessStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDate

internal class SmartListLibrary(private val app: Ouvira, val profile: ProfileLibrary) {
    val store = SmartListStore(app, profile.id)
    private val privacyPrefs = app.getSharedPreferences("ouvira_listening", Context.MODE_PRIVATE)
    val policy = AccessStore.get(app).state
    val family = FamilyGate.revision(app)
    val isActive get() = app.profiles.active === profile
    val historyEnabled get() = privacyPrefs.getBoolean(profile.id, true)
    val historyChanges = privacyPrefs.travelChanges(profile.id).map { historyEnabled }.distinctUntilChanged()

    private data class Gate(
        val policy: AccessState,
        val family: Long,
        val historyEnabled: Boolean?,
        val historyGeneration: Long?
    )

    private fun gate(rules: SmartListRules) = Gate(
        policy.value, family.value,
        if (rules.usesHistory) historyEnabled else null,
        if (rules.usesHistory) profile.privacy.generation else null
    )

    private fun requireActive() {
        if (!isActive) throw IOException("O perfil ativo mudou. Abra as playlists novamente.")
    }

    private fun requireCurrent(rules: SmartListRules, expected: Gate) {
        requireActive()
        if (gate(rules) != expected) throw IOException("O acesso à biblioteca mudou. Tente novamente.")
    }

    private fun requireSaved(entry: SmartList) {
        if (entry !in store.read()) throw staleSmartList()
    }

    private suspend fun evaluate(rules: SmartListRules, expected: Gate): List<Song> = withContext(Dispatchers.IO) {
        requireCurrent(rules, expected)
        if (rules.usesHistory && expected.historyEnabled != true) return@withContext emptyList()
        val index = app.personalIndex()
        val today = LocalDate.now().toEpochDay()
        val history = if (rules.usesHistory) {
            val rows = profile.db.dao().listening().first()
            smartListHistory(index, rows, today)
        } else null
        val context = currentCoroutineContext()
        val songs = evaluateSmartList(rules, index.songs, today, history,
            permitted = { song ->
                context.ensureActive()
                isActive && app.permits(song)
            },
            local = { profile.travelLocal(it) != null }
        )
        requireCurrent(rules, expected)
        songs
    }

    suspend fun preview(rules: SmartListRules) = evaluate(rules, gate(rules))

    suspend fun save(previous: SmartList?, name: String, rules: SmartListRules) = app.profiles.work.withLock {
        requireActive()
        store.save(previous, name, rules)
    }

    suspend fun delete(entry: SmartList) = app.profiles.work.withLock {
        requireActive()
        store.delete(entry)
    }

    suspend fun copyForTravel(entry: SmartList): String = app.profiles.work.withLock {
        requireActive()
        profile.db.withTransaction {
            val dao = profile.db.dao()
            val occupied = dao.lists().first().map { it.name } + listOf(
                "Fila atual", "Favoritas", "Mais ouvidas", "Top 100 do ano", "Adicionadas recentemente"
            )
            val expected = gate(entry.rules)
            val songs = evaluate(entry.rules, expected)
            requireSaved(entry)
            requireCurrent(entry.rules, expected)
            val ids = songs.filter { app.permits(it) }.map { it.id }
            if (ids.isEmpty()) throw IOException("Nenhuma faixa disponível para salvar nesta playlist.")
            val name = smartListCopyName(entry.name, occupied)
            dao.save(Mix(name, ids))
            name
        }
    }

    suspend fun play(vm: LibraryModel, entry: SmartList, onlyLocal: Boolean) {
        val player = vm.controller ?: return vm.message("Conectando ao player…")
        val localOnly = onlyLocal || entry.rules.offline
        val expected = gate(entry.rules)
        val playable = withContext(Dispatchers.IO) {
            val songs = evaluate(entry.rules, expected)
            val online = !localOnly && app.online()
            val driveAccount = if (online) app.readOptionsFor(profile.id).driveAccount else ""
            songs.filter { song ->
                currentCoroutineContext().ensureActive()
                isActive && app.permits(song) && profile.djAvailable(song, localOnly, online, driveAccount)
            }
        }
        requireCurrent(entry.rules, expected)
        requireSaved(entry)
        if (vm.controller !== player || !player.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) {
            return vm.message("O player ainda não está disponível.")
        }
        val songs = playable.filter { app.permits(it) }
        if (songs.isEmpty()) return vm.message(
            if (localOnly) "Nenhuma faixa pronta para ouvir no aparelho." else "Nenhuma faixa disponível para tocar."
        )
        val requests = songs.map { song ->
            if (localOnly) travelRequest(song, profile) else MediaItem.Builder().setMediaId(song.id).build()
        }
        vm.saveBeforeDj(requests)
        requireCurrent(entry.rules, expected)
        requireSaved(entry)
        if (player !== vm.controller) return
        player.shuffleModeEnabled = false
        player.setMediaItems(requests, 0, 0L)
        player.prepare()
        player.play()
    }

}

internal fun ProfileLibrary.djAvailable(song: Song, localOnly: Boolean, online: Boolean, driveAccount: String): Boolean {
    if (travelLocal(song) != null) return true
    if (localOnly || !online) return false
    return when {
        song.offline && files.readable(song.local) -> true
        song.remote.startsWith("content:") -> files.readable(song.remote)
        else -> song.cloud && song.source.startsWith("drive:") &&
            driveAccount.isNotBlank() && song.email() == driveAccount
    }
}
