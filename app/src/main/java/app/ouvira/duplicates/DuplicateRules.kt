package app.ouvira

import java.text.Normalizer

internal enum class DuplicateReason(val exact: Boolean) {
    SAME_FILE(true), SAME_CONTENT(true), SAME_NAME_AND_SIZE(false), SAME_TAGS(false)
}

/** Every reason holds directly between all the songs of the group, never through a third song. */
internal data class DuplicateGroup(val reason: DuplicateReason, val songs: List<Song>) {
    val key: String by lazy { songs.map { it.id }.sorted().joinToString("\n") }
    // Song IDs may contain the Drive account, which has no reason to be in another file.
    val tokens: Set<String> by lazy { songs.mapTo(HashSet()) { shortId(it.id) } }
}

internal data class IgnoredDuplicates(val sets: Set<Set<String>> = emptySet()) {
    private val byMember: Map<String, List<Set<String>>> by lazy {
        val index = HashMap<String, MutableList<Set<String>>>()
        for (set in sets) for (member in set) index.getOrPut(member) { mutableListOf() }.add(set)
        index
    }

    private fun covering(group: DuplicateGroup) =
        byMember[group.tokens.first()].orEmpty().filter { it.containsAll(group.tokens) }

    // Losing a copy keeps the decision. A copy that was not reviewed brings the group back.
    operator fun contains(group: DuplicateGroup) = covering(group).isNotEmpty()
    fun ignore(group: DuplicateGroup) = if (group in this) this else IgnoredDuplicates(sets.plusElement(group.tokens))
    fun restore(group: DuplicateGroup) = IgnoredDuplicates(sets - covering(group).toSet())
}

private const val DUPLICATE_DURATION_MS = 3_000L
private val contentDigest = Regex("[0-9a-fA-F]{32}")
// Only Latin accents. Marks of other scripts can tell two words apart.
private val latinAccents = Regex("[\\u0300-\\u036f]+")
private val duplicateSeparators = Regex("[^\\p{L}\\p{N}\\p{S}\\p{M}]+")
private val bracketedGuest = Regex("[(\\[]\\s*(?:feat|ft|featuring|part)\\b[^)\\]]*[)\\]]")
private val guestSeparator = Regex("\\s*[,;/]\\s*|\\s+(?:feat|ft|featuring|part)\\b\\.?\\s+")
private val copyNumber = Regex("\\s*\\(\\d{1,2}\\)$")
private val genericTitle = Regex("(?:(?:faixa|track|audio|musica|song|untitled|sem titulo|intro|interlude|interludio|outro)\\b ?)?\\d*")
private val unknownNames = setOf("artista desconhecido", "google drive", "unknown artist", "<unknown>", "unknown",
    "sem album", "unknown album")

private val recordingVersions = Regex("\\b(?:" + listOf(
    "live|ao vivo|en vivo|unplugged",
    "acoustic|acustic[oa]",
    "remix(?:es|ed)?|rmx",
    "remaster(?:ed|izad[oa])?",
    "edit|edited|radio version",
    "extended|club mix",
    "explicit[oa]?",
    "clean|censored|censurad[oa]",
    "instrumental|karaoke|playback",
    "a ?cap+ella",
    "demo",
    "cover",
    "sped up|slowed|nightcore",
    "mono",
).joinToString("|") { "($it)" } + ")\\b")

private fun String.plainText(): String {
    val lower = trim().lowercase()
    return if (lower.all { it.code < 128 }) lower
    else Normalizer.normalize(lower, Normalizer.Form.NFD).replace(latinAccents, "")
}

private fun String.plainWords() = plainText().let { it.replace(duplicateSeparators, " ").trim().ifEmpty { it } }
private fun String.knownName() = takeUnless { it.isBlank() || it.plainText() in unknownNames }

private fun versionsOf(words: String): Set<Int> = recordingVersions.findAll(words)
    .mapTo(HashSet()) { match -> (1 until match.groupValues.size).first { match.groupValues[it].isNotEmpty() } }

private class Copy(val song: Song) {
    val album by lazy { song.album.knownName()?.plainWords() }
    val tagKey: String? by lazy {
        val artist = song.artist.knownName()?.plainText()?.split(guestSeparator, limit = 2)?.first()?.plainWords()
        val title = song.title.plainText().replace(bracketedGuest, " ").plainWords()
        when {
            artist.isNullOrEmpty() || title.isEmpty() -> null
            // "Faixa 1" of two different albums says nothing about the recording.
            genericTitle.matches(title) -> album?.let { "$artist\n$title\n$it" }
            else -> "$artist\n$title"
        }
    }
    val fileKey: String? by lazy {
        val name = song.fileName.trim().lowercase()
        val stem = name.substringBeforeLast('.').replace(copyNumber, "")
        if (song.bytes <= 0 || stem.isEmpty()) null
        else "${song.bytes}\n$stem\n${name.substringAfterLast('.', "")}"
    }
    // A band called "Live" in the file name says nothing about the recording.
    val versions: Set<Int> by lazy {
        val artist = song.artist.knownName()?.plainWords().orEmpty()
        // A corrected title must not hide that the original file is another version.
        versionsOf(song.title.plainWords()) + versionsOf(album.orEmpty()) +
            versionsOf(song.originalTitle.orEmpty().plainWords()) + versionsOf(song.originalAlbum.orEmpty().plainWords()) +
            (versionsOf(song.fileName.substringBeforeLast('.').plainWords()) - versionsOf(artist))
    }
    val document: String? by lazy {
        when {
            song.offline -> documentKey(song.local)
            song.remote.startsWith("content:") -> documentKey(song.remote)
            else -> null
        }
    }
    // Drive may report a revision number instead of a digest, and a stale download is another file.
    val digest: String? get() = if (song.source.startsWith("drive:") && song.bytes > 0 &&
        contentDigest.matches(song.revision) && (!song.offline || song.fresh))
        "${song.bytes}\n${song.revision.lowercase()}" else null
}

private fun List<Copy>.repeated(key: (Copy) -> String?): List<List<Copy>> {
    val buckets = LinkedHashMap<String, MutableList<Copy>>()
    for (copy in this) key(copy)?.let { buckets.getOrPut(it) { mutableListOf() }.add(copy) }
    return buckets.values.filter { it.size > 1 }
}

/** Splits by duration after sorting. The limit applies to the whole group, so it cannot drift. */
private fun List<Copy>.byDuration(): List<List<Copy>> {
    val (known, unknown) = partition { it.song.duration > 0 }
    val windows = mutableListOf<MutableList<Copy>>()
    for (copy in known.sortedBy { it.song.duration }) {
        val window = windows.lastOrNull()
        if (window != null && copy.song.duration - window.first().song.duration <= DUPLICATE_DURATION_MS) window.add(copy)
        else windows.add(mutableListOf(copy))
    }
    // With two possible recordings, a file without duration cannot be assigned to either.
    return if (windows.size < 2) listOf(this) else windows + listOf(unknown)
}

private fun List<Copy>.byVersion(): List<List<Copy>> {
    val (tagged, untagged) = partition { it.tagKey != null }
    val versions = tagged.groupBy { it.versions }.values
    return if (versions.size < 2) listOf(this) else versions + listOf(untagged)
}

private val copyOrder = compareByDescending<Song> { it.fresh }.thenBy { it.added }.thenBy { it.id }

/**
 * Compares the original rows, before [LibraryIndex] joins them. Work stays inside buckets that share a key,
 * and [accessible] is only asked about songs that already have a possible copy.
 */
internal fun findDuplicates(rows: List<Song>, accessible: (Song) -> Boolean = { true }): List<DuplicateGroup> {
    val downloads = rows.filter { it.cloud && it.managed && it.offline }.mapTo(HashSet()) { documentKey(it.local) }
    val copies = rows.distinctBy { it.id }
        .filter { !it.hidden && (it.offline || it.cloud && !it.trashed) }
        // A folder scan may list the file that Ouvira downloaded. It is not another copy.
        .filter { downloads.isEmpty() || it.cloud || documentKey(it.local) !in downloads }
        .map(::Copy)
    val access = HashMap<String, Boolean>()
    fun List<Copy>.usable() = filter { copy -> access.getOrPut(copy.song.id) { accessible(copy.song) } }

    // Equal content is transitive, so an entry can join a shared file to a shared digest.
    val parent = HashMap<Copy, Copy>()
    fun root(copy: Copy): Copy {
        var top = copy
        while (true) top = parent[top] ?: break
        var next = copy
        while (next !== top) next = parent.put(next, top) ?: break
        return top
    }
    val equal = LinkedHashSet<Copy>()
    for (bucket in copies.repeated { it.document } + copies.repeated { it.digest }) {
        val usable = bucket.usable()
        if (usable.size < 2) continue
        equal.addAll(usable)
        for (copy in usable.drop(1)) {
            val a = root(usable.first())
            val b = root(copy)
            if (a !== b) parent[b] = a
        }
    }

    val found = mutableListOf<DuplicateGroup>()
    val containing = HashMap<String, MutableList<Set<String>>>()
    fun add(reason: DuplicateReason, group: List<Copy>) {
        if (group.size < 2) return
        val ids = group.mapTo(HashSet()) { it.song.id }
        if (containing[ids.first()].orEmpty().any { it.containsAll(ids) }) return
        ids.forEach { containing.getOrPut(it) { mutableListOf() }.add(ids) }
        found += DuplicateGroup(reason, group.map { it.song }.sortedWith(copyOrder))
    }
    for (group in equal.groupBy(::root).values) {
        val sameFile = group.first().document != null && group.all { it.document == group.first().document }
        add(if (sameFile) DuplicateReason.SAME_FILE else DuplicateReason.SAME_CONTENT, group)
    }

    val similar = mutableListOf<Pair<DuplicateReason, List<Copy>>>()
    for (bucket in copies.repeated { it.fileKey }) {
        for (version in bucket.usable().byVersion()) for (group in version.byDuration())
            similar += DuplicateReason.SAME_NAME_AND_SIZE to group
    }
    for (bucket in copies.repeated { it.tagKey }) {
        for (version in bucket.usable().groupBy { it.versions }.values) {
            val (timed, untimed) = version.partition { it.song.duration > 0 }
            for (group in timed.byDuration()) similar += DuplicateReason.SAME_TAGS to group
            // Without a duration, title and artist are too little. The album must agree as well.
            val albums = untimed.mapNotNullTo(HashSet()) { it.album }
            for (album in version.filter { it.album in albums }.groupBy { it.album }.values)
                for (group in album.byDuration()) similar += DuplicateReason.SAME_TAGS to group
        }
    }
    // Larger groups first, so a group that adds nothing is left out.
    for ((reason, group) in similar.sortedByDescending { it.second.size }) add(reason, group)

    return found.sortedWith(compareBy<DuplicateGroup> { !it.reason.exact }
        .thenBy { it.songs.first().title.plainText() }.thenBy { it.key })
}

/** Names of the known details that change between the copies. */
internal fun DuplicateGroup.differences(): List<String> = buildList {
    fun <T : Any> compare(label: String, value: (Song) -> T?) {
        if (songs.mapNotNullTo(HashSet(), value).size > 1) add(label)
    }
    compare("título") { it.title.trim() }
    compare("artista") { it.artist.knownName()?.trim() }
    compare("álbum") { it.album.knownName()?.trim() }
    compare("duração") { song -> (song.duration / 1000).takeIf { song.duration > 0 } }
    compare("tamanho") { song -> song.bytes.takeIf { it > 0 } }
    compare("formato") { it.fileFormat() }
}

internal fun Song.fileFormat(): String? =
    fileName.substringAfterLast('.', "").uppercase().takeIf { it.length in 1..5 }

/** Valid only for the exact file that was read. */
internal data class FileHash(val local: String, val revision: String, val sha256: String)
internal enum class ContentComparison { IDENTICAL, PARTIAL, DIFFERENT }

internal fun Map<String, FileHash>.contentOf(song: Song): String? =
    get(song.id)?.takeIf { it.local == song.local && it.revision == song.revision }?.sha256

internal fun DuplicateGroup.compareContent(hashes: Map<String, FileHash>): ContentComparison? {
    val read = songs.mapNotNull { hashes.contentOf(it) }
    val different = read.distinct().size
    return when {
        read.size < 2 -> null
        different == read.size -> ContentComparison.DIFFERENT
        different == 1 && read.size == songs.size -> ContentComparison.IDENTICAL
        else -> ContentComparison.PARTIAL
    }
}
