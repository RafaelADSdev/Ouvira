package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class ImportComparisonTest {
    private val a = ImportTrack("A", "Ana")
    private val b = ImportTrack("B", "Bruno")
    private val c = ImportTrack("C", "Clara")
    private val missing = ImportTrack()
    private val first = ImportChoice("studio", ImportTrack("A", "Ana", "Estúdio"))
    private val last = ImportChoice("unavailable", ImportTrack("A", "Ana", "Ao vivo"))

    @Test fun reorderedOccurrencesRetainDistinctChoicesAndAnIdenticalUntitledRow() {
        val previous = playlist("old", ImportEntry(a, first), ImportEntry(b), ImportEntry(a, last),
            ImportEntry(missing, last), ImportEntry(c))
        val draft = playlist("new", ImportEntry(b), ImportEntry(a), ImportEntry(missing), ImportEntry(a),
            ImportEntry(ImportTrack("D")))

        val comparison = ImportComparison(previous, draft)

        assertEquals(listOf(4), comparison.added)
        assertEquals(listOf(4), comparison.removed)
        assertEquals(listOf(1 to 0, 0 to 1, 3 to 2, 2 to 3),
            comparison.reordered.map { it.oldPosition to it.newPosition })
        assertTrue(comparison.conflicts.isEmpty())
        val updated = comparison.updated(keepUncertainChoices = false)
        assertEquals(previous.id, updated.id)
        assertEquals(previous.name, updated.name)
        assertEquals(draft.entries.map { it.track }, updated.entries.map { it.track })
        assertEquals(listOf(null, first, last, last, null), updated.entries.map { it.choice })
    }

    @Test fun insertedRowsDoNotChangeTheRelativeOrderOfRetainedOccurrences() {
        val previous = playlist("old", ImportEntry(a), ImportEntry(b), ImportEntry(a, last))
        val draft = playlist("new", ImportEntry(c), ImportEntry(a), ImportEntry(b), ImportEntry(a))

        val comparison = ImportComparison(previous, draft)

        assertEquals(listOf(0), comparison.added)
        assertTrue(comparison.removed.isEmpty())
        assertTrue(comparison.reordered.isEmpty())
        assertEquals(last, comparison.updated(false).entries[3].choice)
    }

    @Test fun enrichedMetadataDoesNotSwapChoicesBetweenRepeatedOccurrences() {
        val previous = playlist("old", ImportEntry(a, first), ImportEntry(b), ImportEntry(a, last))
        val draft = playlist("new", ImportEntry(a.copy(album = "Álbum da faixa")), ImportEntry(b), ImportEntry(a))

        val comparison = ImportComparison(previous, draft)

        assertTrue(comparison.conflicts.isEmpty())
        assertTrue(comparison.reordered.isEmpty())
        assertEquals(listOf(first, null, last), comparison.updated(false).entries.map { it.choice })
    }

    @Test fun fewerIdenticalOccurrencesRequireReviewBeforeTransferringAnOldChoice() {
        val previous = playlist("old", ImportEntry(a, first), ImportEntry(b), ImportEntry(a, last))
        val draft = playlist("new", ImportEntry(a), ImportEntry(b))

        val comparison = ImportComparison(previous, draft)

        assertEquals(listOf(2), comparison.removed)
        assertEquals(listOf(ImportOccurrence(0, 0, ImportConflict.AMBIGUOUS_OCCURRENCE)), comparison.conflicts)
        assertNull(comparison.updated(false).entries[0].choice)
        assertEquals(first, comparison.updated(true).entries[0].choice)
    }

    @Test fun distinctRecordingsAndManualChoicesAreReportedAsConflicts() {
        val studio = a.copy(album = "Estúdio", duration = 100_000)
        val live = a.copy(album = "Ao vivo", duration = 130_000)
        val previous = playlist("old", ImportEntry(studio, first), ImportEntry(b, first))
        val draft = playlist("new", ImportEntry(live), ImportEntry(b, last))

        val comparison = ImportComparison(previous, draft)

        assertEquals(listOf(ImportConflict.DIFFERENT_RECORDING, ImportConflict.DIFFERENT_CHOICE),
            comparison.conflicts.map { it.conflict })
        assertEquals(listOf(null, last), comparison.updated(false).entries.map { it.choice })
        assertEquals(listOf(first, last), comparison.updated(true).entries.map { it.choice })
    }

    @Test fun exactRecordingWinsWhenAnotherVersionWasRemoved() {
        val studio = a.copy(album = "Estúdio")
        val live = a.copy(album = "Ao vivo")
        val previous = playlist("old", ImportEntry(studio, first), ImportEntry(live, last))
        val draft = playlist("new", ImportEntry(live))

        val comparison = ImportComparison(previous, draft)

        assertEquals(listOf(0), comparison.removed)
        assertTrue(comparison.conflicts.isEmpty())
        assertEquals(last, comparison.updated(false).entries.single().choice)
    }

    @Test fun knownReferencesDistinguishTracksWithTheSameTitleAndArtist() {
        val identified = a.copy(reference = "YouTube abcABC01_-z")
        val other = a.copy(reference = "YouTube zyxZYX01_-a")
        val previous = playlist("old", ImportEntry(identified, first), ImportEntry(other, last))
        val draft = playlist("new", ImportEntry(other), ImportEntry(identified.copy(title = "Novo título")))

        val comparison = ImportComparison(previous, draft)

        assertEquals(listOf(last, first), comparison.updated(false).entries.map { it.choice })
        assertTrue(comparison.added.isEmpty())
        assertEquals(2, comparison.reordered.size)
    }

    @Test fun portableCsvPreservesRowsAndUtf8AndEscapesFormulasAndQuotes() {
        val list = playlist("old", ImportEntry(ImportTrack("Canção, \"Luz\"\nAzul", "  =2+2", "@teste"), last),
            ImportEntry(missing), ImportEntry(ImportTrack(artist = "\tBruno", reference = "YouTube abcABC01_-z")))
        val csv = buildString { writePortableImportCsv(list, this) }
        val bytes = csv.toByteArray(Charsets.UTF_8)
        val portable = parseImportCsv("Viagem", bytes.toString(Charsets.UTF_8))
        val rows = portable.playlist(portable.defaults).tracks

        assertTrue(csv.contains("\"Canção, \"\"Luz\"\"\nAzul\""))
        assertTrue(csv.contains("\"'  =2+2\",\"'@teste\""))
        assertTrue(csv.contains("\"'\tBruno\""))
        assertFalse(csv.contains(last.songId))
        assertEquals(list.entries.map { it.track.title }, rows.map { it.title })
        assertEquals(missing, rows[1])
        assertEquals("YouTube abcABC01_-z", rows[2].reference)
    }

    private fun playlist(id: String, vararg entries: ImportEntry) = ImportedPlaylist(id, "Playlist $id", entries.toList())
}
