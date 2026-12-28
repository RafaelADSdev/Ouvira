package app.ouvira

import java.text.Normalizer
import kotlin.math.abs

internal data class ImportTrack(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val duration: Long = 0,
    val reference: String = "",
    val fileName: String = "",
) {
    val label: String get() = title.ifBlank {
        fileName.substringBeforeLast('.').ifBlank { reference.ifBlank { "Faixa sem título" } }
    }
}

internal data class ImportChoice(val songId: String, val recording: ImportTrack)
internal data class ImportEntry(val track: ImportTrack, val choice: ImportChoice? = null)
internal data class ImportedPlaylist(val id: String, val name: String, val entries: List<ImportEntry>)

private val importWhitespace = Regex("\\s+")
private val accents = Regex("\\p{M}+")
private val apostrophes = Regex("['’‘`´ʼ]")
private val punctuation = Regex("[^\\p{L}\\p{N}\\p{S}]+")

// Same result as folded(), without compiling a pattern for each of thousands of rows.
private fun String.matchKey(): String {
    val lower = lowercase()
    val plain = if (lower.all { it.code < 128 }) lower
        else Normalizer.normalize(lower, Normalizer.Form.NFD).replace(accents, "")
    return plain.trim().replace(importWhitespace, " ")
}

// Expects a matchKey. Names made only of punctuation, such as "!!!", keep their own key.
private fun String.words() = replace(apostrophes, "").replace(punctuation, " ").trim().ifEmpty { this }

private fun Song.recording() = ImportTrack(
    title = title.importText(),
    artist = artist.takeUnless { it == "Artista desconhecido" || it == "Google Drive" }.orEmpty().importText(),
    album = album.takeUnless { it == "Sem álbum" }.orEmpty().importText(),
    duration = duration,
)

internal fun Song.asImportChoice() = ImportChoice(id, recording())

internal enum class ImportMatchKind { FOUND, REVIEW, MISSING, UNAVAILABLE }

internal data class ImportMatch(
    val kind: ImportMatchKind,
    val song: Song? = null,
    val suggestions: List<Song> = emptyList(),
)

private const val SUGGESTION_LIMIT = 50
private const val DURATION_TOLERANCE_MS = 3_000

private class MatchKeys(val track: ImportTrack) {
    val title = track.title.matchKey()
    val titleWords = title.words()
    val base = baseTitle(title)
    val artist = track.artist.matchKey()
    val artistWords = artist.words()
    val mainArtist = artist.split(artistSeparator, limit = 2).first().words().ifEmpty { artistWords }
    val album = track.album.matchKey()
    val albumWords = album.words()
    val fileStem = track.fileName.substringBeforeLast('.').matchKey()
    val fileWords = fileStem.words()

    // A band called "Live" in the file name says nothing about the recording.
    val versions by lazy(LazyThreadSafetyMode.PUBLICATION) {
        versionsIn(titleWords) + versionsIn(albumWords) + (versionsIn(fileWords) - versionsIn(artistWords))
    }
}

private class LibraryRecording(val song: Song) {
    val keys = MatchKeys(song.recording().copy(fileName = song.fileName.importText()))
    val searchable by lazy(LazyThreadSafetyMode.PUBLICATION) {
        "${song.title} ${song.artist} ${song.album} ${song.fileName}".matchKey()
    }
    val searchableWords by lazy(LazyThreadSafetyMode.PUBLICATION) { searchable.words() }
}

/** Only sees the songs of the given index, which is already limited to the active profile. */
internal class ImportMatcher(private val index: LibraryIndex) {
    private val available = index.songs
        .filter { !it.hidden && (it.offline || it.cloud && !it.trashed) }
        .map(::LibraryRecording)
    private val availableIds = available.mapTo(HashSet()) { it.song.id }
    private val byTitle = groupByKeys { listOf(it.titleWords) }
    private val byBase = groupByKeys { listOf(it.base) }
    private val byFile = groupByKeys { listOf(it.fileWords) }
    private val byArtistTitle = groupByKeys { it.withArtist(it.titleWords) }
    private val byArtistBase = groupByKeys { it.withArtist(it.base) }

    fun match(entry: ImportEntry): ImportMatch {
        val choice = entry.choice
        if (choice != null) {
            val selected = index.byId[choice.songId]
            if (selected != null && selected.id in availableIds) return ImportMatch(ImportMatchKind.FOUND, selected)
            val wanted = MatchKeys(choice.recording)
            // A hidden song was blocked on purpose, so another copy must not take its place.
            val recovered = if (selected?.hidden == true) null else recover(wanted)
            return if (recovered != null) ImportMatch(ImportMatchKind.FOUND, recovered)
            else ImportMatch(ImportMatchKind.UNAVAILABLE,
                suggestions = suggestions(wanted).ifEmpty { suggestions(MatchKeys(entry.track)) })
        }
        val wanted = MatchKeys(entry.track)
        val exact = automatic(wanted)
        if (exact != null) return ImportMatch(ImportMatchKind.FOUND, exact)
        val suggestions = suggestions(wanted)
        return if (suggestions.isEmpty()) ImportMatch(ImportMatchKind.MISSING)
        else ImportMatch(ImportMatchKind.REVIEW, suggestions = suggestions)
    }

    fun search(query: String): List<Song> {
        val key = query.matchKey()
        if (key.isEmpty()) return available.take(SUGGESTION_LIMIT).map { it.song }
        if (key.none(Char::isLetterOrDigit)) {
            val parts = key.split(' ')
            return available.asSequence().filter { row -> parts.all { it in row.searchable } }
                .take(SUGGESTION_LIMIT).map { it.song }.toList()
        }
        val phrase = key.words()
        val words = phrase.split(' ')
        // The sort is stable: equally relevant songs stay in library order.
        return available.filter { row -> words.all { it in row.searchableWords } }.sortedBy { row ->
            val title = row.keys.titleWords
            when {
                title == phrase -> 0
                title.startsWith(phrase) -> 1
                words.all { it in title } -> 2
                else -> 3
            }
        }.take(SUGGESTION_LIMIT).map { it.song }
    }

    private fun automatic(wanted: MatchKeys): Song? {
        val rows = sameRecording(wanted)
        val confirmed = rows.filter { sameText(wanted, it.keys) }
            .ifEmpty { rows.filter { equivalentText(wanted, it.keys) } }
        if (confirmed.size < 2) return confirmed.firstOrNull()?.song
        val sameAlbum = confirmed.filter { wanted.album.isNotEmpty() && it.keys.albumWords == wanted.albumWords }
            .ifEmpty { confirmed }
        return (sameAlbum.singleOrNull() ?: sameAlbum.singleOrNull {
            wanted.fileWords.isNotEmpty() && it.keys.fileWords == wanted.fileWords
        })?.song
    }

    // The listener picked this exact recording. Accept a moved file or the copy on a
    // new device, but let them decide if any saved detail differs or two copies fit.
    private fun recover(wanted: MatchKeys): Song? = sameRecording(wanted).singleOrNull {
        sameText(wanted, it.keys) && wanted.album == it.keys.album &&
            (wanted.track.duration > 0) == (it.keys.track.duration > 0)
    }?.song

    private fun sameRecording(wanted: MatchKeys): List<LibraryRecording> {
        if (wanted.title.isEmpty() || wanted.artist.isEmpty()) return emptyList()
        return wanted.withArtist(wanted.titleWords).flatMap { byArtistTitle[it].orEmpty() }
            .distinctBy { it.song.id }
            .filter { closeDuration(wanted, it.keys) && wanted.versions == it.keys.versions }
    }

    private fun sameText(wanted: MatchKeys, offered: MatchKeys) =
        wanted.title == offered.title && wanted.artist == offered.artist &&
            (wanted.album.isEmpty() || offered.album.isEmpty() || wanted.album == offered.album)

    private fun equivalentText(wanted: MatchKeys, offered: MatchKeys): Boolean {
        if (wanted.titleWords != offered.titleWords) return false
        val sameAlbum = wanted.albumWords == offered.albumWords
        if (wanted.artistWords == offered.artistWords) {
            return sameAlbum || wanted.album.isEmpty() || offered.album.isEmpty()
        }
        // Services often export only the first artist. Album and duration must then agree.
        return (wanted.mainArtist == offered.artistWords || offered.mainArtist == wanted.artistWords) &&
            sameAlbum && wanted.album.isNotEmpty() && wanted.track.duration > 0 && offered.track.duration > 0
    }

    private fun closeDuration(wanted: MatchKeys, offered: MatchKeys) =
        wanted.track.duration <= 0 || offered.track.duration <= 0 ||
            abs(wanted.track.duration - offered.track.duration) <= DURATION_TOLERANCE_MS

    // Goes from the strongest clue to the weakest and stops at the limit, so a very
    // common title does not make each pending entry scan the library.
    private fun suggestions(wanted: MatchKeys): List<Song> {
        val found = LinkedHashMap<String, Song>()
        fun add(rows: List<LibraryRecording>?) {
            for (row in rows.orEmpty()) {
                if (found.size >= SUGGESTION_LIMIT) return
                found[row.song.id] = row.song
            }
        }
        wanted.withArtist(wanted.titleWords).forEach { add(byArtistTitle[it]) }
        wanted.withArtist(wanted.base).forEach { add(byArtistBase[it]) }
        add(byFile[wanted.fileWords])
        add(byTitle[wanted.titleWords])
        add(byTitle[wanted.fileWords])
        if (wanted.title.isEmpty()) {
            val name = wanted.fileStem.replace(trackNumber, "")
            add(byTitle[name.words()])
            add(byTitle[name.substringAfterLast(" - ").words()])
        } else {
            add(byBase[wanted.base])
            // Files without tags usually carry both names in the title.
            if (wanted.artist.isNotEmpty()) {
                add(byTitle["${wanted.artistWords} ${wanted.titleWords}"])
                add(byTitle["${wanted.titleWords} ${wanted.artistWords}"])
            }
        }
        return found.values.toList()
    }

    private fun MatchKeys.withArtist(name: String): List<String> =
        if (name.isEmpty() || artistWords.isEmpty()) emptyList()
        else listOf("$artistWords\n$name", "$mainArtist\n$name").distinct()

    // Blank names never become a key: an entry with only an ID must not match untitled songs.
    private fun groupByKeys(keys: (MatchKeys) -> List<String>): Map<String, List<LibraryRecording>> {
        val groups = HashMap<String, MutableList<LibraryRecording>>()
        for (row in available) {
            for (key in keys(row.keys)) if (key.isNotEmpty()) groups.getOrPut(key) { mutableListOf() }.add(row)
        }
        return groups
    }
}

private val artistSeparator = Regex("\\s*[,;/&]\\s*|\\s+(?:feat|ft|featuring|with|com|and|e|x)\\b\\.?\\s+")
private val trackNumber = Regex("^\\d{1,3}\\s*[-.)]\\s+")
private val guestArtist = Regex("\\s(?:feat|ft|featuring)\\b.*")
private val trailingVersion =
    Regex("\\s(?:ao vivo|acoustic|acustic[oa]|remix|remaster(?:ed|izad[oa])?|radio edit|explicit)(?:\\s\\d{4})?$")

private fun baseTitle(title: String): String {
    val name = title.replace(trackNumber, "").substringBefore(" (").substringBefore(" [").substringBefore(" - ")
    return name.replace(guestArtist, "").words().replace(trailingVersion, "").ifEmpty { title.words() }
}

// Each group is one kind of version, whatever word or language names it.
private val versionNames = Regex("\\b(?:" + listOf(
    "live|ao vivo|en vivo|unplugged",
    "acoustic|acustic[oa]",
    "remix(?:es|ed)?",
    "remaster(?:ed|izad[oa])?",
    "radio (?:edit|version)",
    "extended|club mix",
    "explicit[oa]?",
    "clean|censored|censurad[oa]",
    "instrumental|karaoke|playback",
    "a ?cap+ella",
    "demo",
    "cover",
    "sped up|slowed|nightcore",
).joinToString("|") { "($it)" } + ")\\b")

private fun versionsIn(words: String): Set<Int> = versionNames.findAll(words)
    .mapTo(HashSet()) { match -> (1 until match.groupValues.size).first { match.groupValues[it].isNotEmpty() } }

internal fun importDownloadCandidates(songs: List<Song>, jobs: List<Transfer>): List<Song> {
    val inProgress = jobs.filter { it.error.isBlank() }.mapTo(HashSet()) { it.id }
    return songs.distinctBy { it.id }.filter { it.cloud && !it.fresh && !it.trashed && it.id !in inProgress }
}
