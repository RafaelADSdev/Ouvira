package app.ouvira

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

// Marca de origem nas faixas carregadas de uma fila salva. Adições e remoções feitas no
// player continuam vinculadas. Uma substituição completa (vm.play, Android Auto, sessões
// salvas) chega sem a marca e deixa a fila salva desvinculada.
internal const val MULTI_QUEUE_OWNER = "app.ouvira.multiqueue.owner"

internal fun Player.multiQueueOwners(): Set<String> =
    (0 until mediaItemCount).mapNotNullTo(HashSet<String>()) {
        getMediaItemAt(it).requestMetadata.extras?.getString(MULTI_QUEUE_OWNER)
    }

// Confere a fila inteira antes de qualquer troca, com o mesmo índice pessoal do player
// (acesso e controle parental já aplicados). Separa "ausente" de "proibida neste perfil".
// Deve rodar fora da thread principal: lê o disco e o banco.
internal suspend fun Ouvira.multiQueueReview(queue: Checkpoint): Pair<LibraryIndex, Map<String, TrackState>> {
    val profile = profiles.active
    val allowed = personalIndex()
    val known = profile.db.dao().visibleRows().mapTo(HashSet<String>()) { it.id }
    val connected = online()
    val driveAccount = readOptions().driveAccount
    val strict = queue.localOnlyIds.toHashSet()
    val states = queue.ids.distinct().associateWith { id ->
        val song = allowed.byId[id]
        val strictLocal = id in strict
        val localCopy = song != null && localCopyReady(profile, song, strictLocal)
        val stream = song != null && !strictLocal && streamable(song, connected, driveAccount)
        trackState(
            present = song != null || id in known,
            permitted = song != null,
            strictLocal = strictLocal,
            localCopy = localCopy,
            streamable = stream,
        )
    }
    return allowed to states
}

// Monta os itens na mesma ordem da fila salva, preservando ocorrências repetidas (A-B-A).
// Faixas estritamente locais usam o mesmo caminho do Modo Viagem.
internal fun Ouvira.multiQueueItems(queue: Checkpoint, index: LibraryIndex, owner: String): List<MediaItem> {
    val profile = profiles.active
    val strict = queue.localOnlyIds.toHashSet()
    return queue.ids.map { id ->
        multiQueueItem(this, profile, index.byId.getValue(id), id in strict, owner)
    }
}

private fun multiQueueItem(app: Ouvira, profile: ProfileLibrary, song: Song, strict: Boolean, owner: String): MediaItem {
    val base = if (strict) song.travelItem(app, profile) else song.item(app)
    val extras = Bundle().apply {
        putString(MULTI_QUEUE_OWNER, owner)
        if (strict) putString(TRAVEL_OFFLINE_ONLY, profile.id)
    }
    return base.buildUpon()
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setExtras(extras).build())
        .build()
}

private fun Ouvira.localCopyReady(profile: ProfileLibrary, song: Song, strictLocal: Boolean): Boolean =
    if (strictLocal) profile.travelLocal(song) != null else song.offline && profile.files.readable(song.local)

private fun streamable(song: Song, online: Boolean, driveAccount: String): Boolean =
    online && song.cloud && !song.trashed && (song.remote.startsWith("content:") || song.email() == driveAccount)

// Revalida o perfil antes de cada ação. Uma troca de perfil em andamento também bloqueia.
private fun Ouvira.requireMultiQueueProfile(profileId: String) {
    if (profiles.work.isLocked) throw MultiQueueRefusal("Aguarde a troca de perfil terminar.")
    if (profiles.active.id != profileId) throw MultiQueueRefusal("O perfil mudou. Abra as filas novamente.")
}

// Recusas viram mensagem na tela. Outras falhas seguem o tratamento geral do LibraryModel.
private fun LibraryModel.guardedMultiQueue(block: suspend () -> Unit) {
    task {
        try {
            block()
        } catch (refusal: MultiQueueRefusal) {
            message(refusal.message.orEmpty())
        }
    }
}

// Troca confirmada pelo usuário. Ordem: revalidar perfil e acesso, conferir a fila inteira,
// guardar a fila que sai e marcar a escolhida (uma gravação), e só então trocar o player.
// Se a validação falhar, nada é gravado e a fila atual continua como estava.
internal fun LibraryModel.switchMultiQueue(
    store: MultiQueueStore,
    profileId: String,
    target: NamedQueue,
    onChanged: () -> Unit,
) {
    val player = controller ?: return message("Aguarde a conexão com o player.")
    guardedMultiQueue {
        app.requireMultiQueueProfile(profileId)
        val profile = app.profiles.active
        val items = withContext(Dispatchers.IO) { app.resolveNamedQueue(target) }
        app.requireMultiQueueProfile(profileId)
        val load = profile.playback.loadNamedQueue ?: throw MultiQueueRefusal("Aguarde a conexão com o player.")
        val inUse = player.captureQueue()
        val owners = player.multiQueueOwners()
        lateinit var original: MultiQueueState
        val changed = store.change {
            original = it
            it.switchTo(target, inUse, owners, System.currentTimeMillis(), UUID.randomUUID().toString())
        }
        try {
            app.requireMultiQueueProfile(profileId)
            if (load !== profile.playback.loadNamedQueue || controller !== player)
                throw MultiQueueRefusal("A conexão com o player mudou. Tente novamente.")
            load(inUse, target, items)
        } catch (failure: Exception) {
            store.change { if (it == changed) original else it }
            throw failure
        } finally {
            onChanged()
        }
        message("Fila «${target.name}» carregada. Toque em reproduzir para continuar.")
    }
}

internal fun LibraryModel.createMultiQueue(
    store: MultiQueueStore,
    profileId: String,
    name: String,
    onChanged: () -> Unit,
) {
    val player = controller ?: return message("Aguarde a conexão com o player.")
    guardedMultiQueue {
        app.requireMultiQueueProfile(profileId)
        val inUse = player.captureQueue() ?: throw MultiQueueRefusal("Sua fila está vazia.")
        val clean = cleanMultiQueueName(name)
            ?: throw MultiQueueRefusal("Use de 1 a $MULTI_QUEUE_NAME_LIMIT caracteres no nome.")
        store.change { it.createQueue(clean, inUse, System.currentTimeMillis(), UUID.randomUUID().toString()) }
        onChanged()
        message("Fila «$clean» criada a partir da fila em uso.")
    }
}

internal fun LibraryModel.updateMultiQueue(
    store: MultiQueueStore,
    profileId: String,
    target: NamedQueue,
    onChanged: () -> Unit,
) {
    val player = controller ?: return message("Aguarde a conexão com o player.")
    guardedMultiQueue {
        app.requireMultiQueueProfile(profileId)
        val inUse = player.captureQueue() ?: throw MultiQueueRefusal("Sua fila está vazia.")
        val owners = player.multiQueueOwners()
        store.change { it.updateQueue(target, inUse, owners, System.currentTimeMillis()) }
        onChanged()
        message("Fila «${target.name}» atualizada.")
    }
}

internal fun LibraryModel.renameMultiQueue(
    store: MultiQueueStore,
    profileId: String,
    target: NamedQueue,
    name: String,
    onChanged: () -> Unit,
) {
    guardedMultiQueue {
        app.requireMultiQueueProfile(profileId)
        store.change { it.renameQueue(target, name) }
        onChanged()
        message("Nome da fila atualizado.")
    }
}

internal fun LibraryModel.deleteMultiQueue(
    store: MultiQueueStore,
    profileId: String,
    target: NamedQueue,
    onChanged: () -> Unit,
) {
    guardedMultiQueue {
        app.requireMultiQueueProfile(profileId)
        store.change { it.deleteQueue(target) }
        onChanged()
        message("Fila excluída. As músicas foram mantidas.")
    }
}
