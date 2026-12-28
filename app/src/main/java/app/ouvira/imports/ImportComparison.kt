package app.ouvira

import kotlin.math.abs

internal enum class ImportConflict { AMBIGUOUS_OCCURRENCE, DIFFERENT_RECORDING, DIFFERENT_CHOICE }

internal data class ImportOccurrence(
    val oldPosition: Int,
    val newPosition: Int,
    val conflict: ImportConflict? = null,
)

internal class ImportComparison(val destination: ImportedPlaylist, val incoming: ImportedPlaylist) {
    private val retained = matchOccurrences()
    private val byNewPosition = retained.associateBy { it.newPosition }
    private val oldPositions = retained.mapTo(HashSet()) { it.oldPosition }
    val added = incoming.entries.indices.filterNot(byNewPosition::containsKey)
    val removed = destination.entries.indices.filterNot { it in oldPositions }
    val reordered = retained.sortedBy { it.oldPosition }.zip(retained.sortedBy { it.newPosition })
        .mapNotNull { (before, after) -> after.takeIf { before.oldPosition != after.oldPosition } }
    val conflicts = retained.filter { it.conflict != null }.sortedBy { it.newPosition }

    fun updated(keepUncertainChoices: Boolean): ImportedPlaylist = destination.copy(
        entries = incoming.entries.mapIndexed { position, entry ->
            val occurrence = byNewPosition[position]
            if (entry.choice != null || occurrence == null) return@mapIndexed entry
            if (occurrence.conflict != null && !keepUncertainChoices) return@mapIndexed entry
            entry.copy(choice = destination.entries[occurrence.oldPosition].choice)
        },
    )

    private fun matchOccurrences(): List<ImportOccurrence> {
        val oldGroups = destination.entries.indices.groupBy { destination.entries[it].track.comparisonKey() }
        val newGroups = incoming.entries.indices.groupBy { incoming.entries[it].track.comparisonKey() }
        return newGroups.flatMap { (identity, after) ->
            val before = oldGroups[identity] ?: return@flatMap emptyList()
            val oldByTrack = before.groupBy { destination.entries[it].track }
            val newByTrack = after.groupBy { incoming.entries[it].track }

            // Identical repeats only have their occurrence order to distinguish them.
            if (before.size == after.size && (oldByTrack.size == 1 || newByTrack.size == 1)) {
                return@flatMap pair(before, after)
            }

            val exact = newByTrack.flatMap { (track, positions) -> pair(oldByTrack[track].orEmpty(), positions) }
            val exactOld = exact.mapTo(HashSet()) { it.oldPosition }
            val exactNew = exact.mapTo(HashSet()) { it.newPosition }
            exact + pair(before.filterNot { it in exactOld }, after.filterNot { it in exactNew })
        }
    }

    private fun pair(before: List<Int>, after: List<Int>): List<ImportOccurrence> {
        val oldChoices = before.map { destination.entries[it].choice }.toSet()
        val ambiguous = (before.size > after.size && oldChoices.size > 1) ||
            (before.size < after.size && oldChoices.any { it != null })
        return before.zip(after) { oldPosition, newPosition ->
            val old = destination.entries[oldPosition]
            val new = incoming.entries[newPosition]
            val conflict = when {
                old.choice != null && new.choice != null && old.choice != new.choice -> ImportConflict.DIFFERENT_CHOICE
                ambiguous -> ImportConflict.AMBIGUOUS_OCCURRENCE
                old.choice != null && old.track.mayBeDifferentRecording(new.track) -> ImportConflict.DIFFERENT_RECORDING
                else -> null
            }
            ImportOccurrence(oldPosition, newPosition, conflict)
        }
    }
}

private data class ImportTrackKey(
    val reference: String = "", val title: String = "", val artist: String = "", val file: String = "",
    val unidentified: ImportTrack? = null,
)

private fun ImportTrack.comparisonKey() = when {
    reference.isNotBlank() -> ImportTrackKey(reference = reference)
    title.isNotBlank() -> ImportTrackKey(title = title.folded(), artist = artist.folded())
    fileName.isNotBlank() -> ImportTrackKey(file = fileName.folded())
    else -> ImportTrackKey(unidentified = this)
}

private fun ImportTrack.mayBeDifferentRecording(other: ImportTrack): Boolean =
    album.isNotBlank() && other.album.isNotBlank() && album.folded() != other.album.folded() ||
        duration > 0 && other.duration > 0 && abs(duration - other.duration) > 3_000

internal fun ImportedPlaylist.sameFileTracks(other: ImportedPlaylist): Boolean =
    name == other.name && entries.size == other.entries.size &&
        entries.indices.all { entries[it].track == other.entries[it].track }
