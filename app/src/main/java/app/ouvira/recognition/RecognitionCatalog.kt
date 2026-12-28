package app.ouvira

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class RecognitionCatalog private constructor(
    private val keysById: Map<String, String>,
    val byKey: Map<String, Song>,
) {
    val rows = byKey.entries.toList()

    suspend fun update(rows: List<Song>, keyFor: (Song) -> String = Song::referenceKey): RecognitionCatalog {
        val context = currentCoroutineContext()
        val keys = HashMap<String, String>()
        val songs = linkedMapOf<String, Song>()
        for (song in rows) {
            context.ensureActive()
            if (!song.canIndex()) continue
            val previousKey = keysById[song.id]
            val previousSong = previousKey?.let(byKey::get)
            val key = if (previousKey != null && previousSong != null && song.sameReference(previousSong)) {
                previousKey
            } else keyFor(song)
            keys[song.id] = key
            songs[key] = song
        }
        return RecognitionCatalog(keys, songs)
    }

    companion object {
        val Empty = RecognitionCatalog(emptyMap(), emptyMap())
    }
}

internal data class ReferenceUpdate(
    val signatures: Map<String, ByteArray>,
    val reused: Int,
    val unavailable: Int,
    val unreadable: Int,
)

internal suspend fun updateReferences(
    selected: Map<String, Song>,
    existing: Map<String, ByteArray>,
    validate: suspend (Song) -> Song?,
    fingerprint: suspend (Song) -> ByteArray?,
    onProgress: (processed: Int) -> Unit,
    onVerify: (processed: Int, total: Int) -> Unit,
): ReferenceUpdate {
    require(selected.size <= MAX_REFERENCES)
    val context = currentCoroutineContext()
    val next = linkedMapOf<String, ByteArray>()
    var unavailable = 0
    var unreadable = 0
    for ((i, entry) in selected.entries.withIndex()) {
        context.ensureActive()
        onProgress(i)
        val key = entry.key
        val saved = existing[key]
        if (saved != null) {
            next[key] = saved
            continue
        }
        val current = validate(entry.value)
        if (current == null) {
            unavailable++
            continue
        }
        val signature = fingerprint(current)
        if (signature == null || signature.isEmpty()) unreadable++
        else next[key] = signature
    }

    val accepted = linkedMapOf<String, ByteArray>()
    for ((i, entry) in next.entries.withIndex()) {
        context.ensureActive()
        onVerify(i, next.size)
        if (validate(selected.getValue(entry.key)) != null) accepted[entry.key] = entry.value
        else unavailable++
    }
    context.ensureActive()
    return ReferenceUpdate(accepted, accepted.keys.count { it in existing }, unavailable, unreadable)
}
