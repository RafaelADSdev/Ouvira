package app.ouvira

private const val DURATION_TOLERANCE_MS = 3_000
private val tagSpaces = Regex("""[\s\p{Z}]+""")
private val fallbackArtists = setOf("", "artista desconhecido", "google drive")
private val fallbackAlbums = setOf("", "sem album", "album desconhecido", "arquivos locais", "pastas locais", "downloads offline")

private fun String.normalizedBackupText() = folded().replace(tagSpaces, " ").trim()

private fun LibraryBackupTags.normalized() =
    LibraryBackupTags(title.normalizedBackupText(), artist.normalizedBackupText(), album.normalizedBackupText())

private fun Song.effectiveTags() = LibraryBackupTags(title, artist, album)

private fun Song.originalTags() =
    LibraryBackupTags(originalTitle ?: title, originalArtist ?: artist, originalAlbum ?: album)

private fun Song.hasLocalEdit() = originalTitle != null || originalArtist != null || originalAlbum != null

internal data class LibraryBackupExport(
    val backup: LibraryBackup,
    val omittedPlaylists: Int,
    val omittedSessions: Int
)

internal fun prepareLibraryBackup(
    index: LibraryIndex,
    mixes: List<Mix>,
    savedSessions: List<SavedSession>
): LibraryBackupExport {
    val songs = index.songs.sortedBy { it.id }
    val positions = songs.mapIndexed { position, song -> song.id to position }.toMap()
    fun items(ids: List<String>): List<Int>? {
        if (ids.isEmpty()) return null
        return ids.map { id ->
            val canonical = index.byId[id]?.id ?: return null
            positions.getValue(canonical)
        }
    }
    val tracks = songs.map { song ->
        LibraryBackupTrack(song.originalTags(), song.duration, song.favorite,
            song.effectiveTags().takeIf { song.hasLocalEdit() })
    }
    val playlists = mixes.mapNotNull { mix ->
        items(index.playlistIds(mix.ids))?.let { LibraryBackupPlaylist(mix.name, it) }
    }
    val sessions = savedSessions.mapNotNull { session ->
        val queue = session.queue
        items(queue.ids)?.let { LibraryBackupSession(session.name, it, queue.current, queue.position) }
    }
    return LibraryBackupExport(LibraryBackup(tracks, playlists, sessions), mixes.size - playlists.size,
        savedSessions.size - sessions.size)
}

internal enum class LibraryBackupMatchKind { MATCHED, MISSING, AMBIGUOUS }

internal data class LibraryBackupMatch(
    val kind: LibraryBackupMatchKind,
    val songId: String? = null,
    val duration: Long? = null,
    val revision: String? = null
)

internal data class LibraryBackupTagUpdate(val id: String, val tags: LibraryBackupTags)

internal data class LibraryBackupSessionContent(val ids: List<String>, val current: Int, val position: Long)

internal data class LibraryBackupSessionUpdate(val name: String, val content: LibraryBackupSessionContent)

internal data class LibraryBackupPlan(
    val matches: List<LibraryBackupMatch>,
    val favorites: List<String>,
    val edits: List<LibraryBackupTagUpdate>,
    val playlists: List<Mix>,
    val sessions: List<LibraryBackupSessionUpdate>,
    val editConflicts: Int,
    val nameConflicts: Int,
    val incompletePlaylists: Int,
    val incompleteSessions: Int,
    val existingPlaylists: Int,
    val existingSessions: Int
) {
    val hasChanges get() = favorites.isNotEmpty() || edits.isNotEmpty() || playlists.isNotEmpty() || sessions.isNotEmpty()
}

private class BackupCandidates(songs: List<Song>) {
    private val unspecified = songs.filter { it.duration <= 0 }
    private val timed = songs.filter { it.duration > 0 }.sortedBy { it.duration }

    fun forTrack(track: LibraryBackupTrack, normalized: LibraryBackupTags): List<Song> {
        if (normalized.title.isEmpty() || (normalized.artist in fallbackArtists && normalized.album in fallbackAlbums)) {
            return emptyList()
        }
        val unknown = unspecified.asSequence()
        if (track.durationMs == 0L) return (unknown + timed.asSequence()).take(2).toList()
        val first = lowerBound(track.durationMs - DURATION_TOLERANCE_MS)
        val compatible = timed.subList(first, timed.size).asSequence()
            .takeWhile { it.duration <= track.durationMs + DURATION_TOLERANCE_MS }
        return (unknown + compatible).take(2).toList()
    }

    private fun lowerBound(duration: Long): Int {
        var start = 0
        var end = timed.size
        while (start < end) {
            val middle = start + (end - start) / 2
            if (timed[middle].duration < duration) start = middle + 1 else end = middle
        }
        return start
    }
}

private val suffixPattern = Regex(""" \(([2-9]|[1-9]\d+)\)$""")

private fun backupName(base: String, number: Int): String {
    if (number == 1) return base
    val suffix = " ($number)"
    val prefix = base.take(BACKUP_NAME_LIMIT - suffix.length)
    return prefix.dropLastWhile { it.isHighSurrogate() }.trimEnd() + suffix
}

private class BackupNames<T>(existing: List<Pair<String, T>>, reserved: List<String> = emptyList()) {
    private val entries = existing.toMutableList()
    private val occupied = (reserved + existing.map { it.first }).mapTo(hashSetOf()) { it.normalizedBackupText() }

    fun nameFor(base: String, content: T): String? {
        if (entries.any { (name, previous) ->
                if (previous != content) return@any false
                val number = suffixPattern.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val normalized = name.normalizedBackupText()
                normalized == base.normalizedBackupText() || normalized == backupName(base, number).normalizedBackupText()
            }) return null
        var number = 1
        while (true) {
            val candidate = backupName(base, number++)
            if (occupied.add(candidate.normalizedBackupText())) {
                entries += candidate to content
                return candidate
            }
        }
    }
}

internal fun planLibraryBackup(
    backup: LibraryBackup,
    index: LibraryIndex,
    mixes: List<Mix>,
    savedSessions: List<SavedSession>
): LibraryBackupPlan {
    val candidatesByTag = index.songs.groupBy { it.originalTags().normalized() }.mapValues { BackupCandidates(it.value) }
    val candidates = backup.tracks.map { track ->
        val tags = track.original.normalized()
        candidatesByTag[tags]?.forTrack(track, tags).orEmpty()
    }
    val claimed = candidates.mapNotNull { it.singleOrNull()?.id }.groupingBy { it }.eachCount()
    val favorites = mutableListOf<String>()
    val edits = mutableListOf<LibraryBackupTagUpdate>()
    var editConflicts = 0
    val matches = candidates.mapIndexed { occurrence, choices ->
        if (choices.isEmpty()) return@mapIndexed LibraryBackupMatch(LibraryBackupMatchKind.MISSING)
        val song = choices.singleOrNull()
        if (song == null || claimed.getValue(song.id) > 1) {
            return@mapIndexed LibraryBackupMatch(LibraryBackupMatchKind.AMBIGUOUS)
        }
        val track = backup.tracks[occurrence]
        if (track.favorite && !song.favorite) favorites += song.id
        val edit = track.edit
        if (edit != null && edit != song.effectiveTags()) {
            if (song.hasLocalEdit() || song.trashed) editConflicts++ else edits += LibraryBackupTagUpdate(song.id, edit)
        }
        LibraryBackupMatch(LibraryBackupMatchKind.MATCHED, song.id, song.duration, song.revision)
    }

    fun resolve(items: List<Int>): List<String>? = items.map { matches[it].songId ?: return null }
    // Keep unavailable IDs in existing collections so a partial collection
    // cannot compare equal to a fully resolved import.
    fun canonical(ids: List<String>) = ids.map { index.byId[it]?.id ?: it }
    val playlistNames = BackupNames(mixes.map { it.name to index.playlistIds(it.ids) },
        reserved = listOf("Fila atual", "Favoritas", "Mais ouvidas", "Top 100 do ano", "Adicionadas recentemente"))
    val sessionNames = BackupNames(savedSessions.map {
        it.name to LibraryBackupSessionContent(canonical(it.queue.ids), it.queue.current, it.queue.position)
    })
    var nameConflicts = 0
    var incompletePlaylists = 0
    var incompleteSessions = 0
    var existingPlaylists = 0
    var existingSessions = 0
    val playlists = backup.playlists.mapNotNull { playlist ->
        val ids = resolve(playlist.items)
        if (ids == null) {
            incompletePlaylists++
            return@mapNotNull null
        }
        val base = playlist.name.trim()
        val name = playlistNames.nameFor(base, ids)
        if (name == null) {
            existingPlaylists++
            return@mapNotNull null
        }
        if (name != base) nameConflicts++
        Mix(name, ids)
    }
    val sessions = backup.sessions.mapNotNull { session ->
        val ids = resolve(session.items)
        if (ids == null) {
            incompleteSessions++
            return@mapNotNull null
        }
        val content = LibraryBackupSessionContent(ids, session.current, session.positionMs)
        val base = session.name.trim()
        val name = sessionNames.nameFor(base, content)
        if (name == null) {
            existingSessions++
            return@mapNotNull null
        }
        if (name != base) nameConflicts++
        LibraryBackupSessionUpdate(name, content)
    }
    return LibraryBackupPlan(matches, favorites, edits, playlists, sessions, editConflicts, nameConflicts,
        incompletePlaylists, incompleteSessions, existingPlaylists, existingSessions)
}
