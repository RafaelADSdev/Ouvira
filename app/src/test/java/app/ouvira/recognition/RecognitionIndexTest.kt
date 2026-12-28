package app.ouvira

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecognitionIndexTest {
    @get:Rule val temp = TemporaryFolder()
    private val song = Song("id-privado", "email@example.com", "Título privado", "", "", "", "", "audio/wav",
        local = "file:///storage/emulated/0/particular.wav", revision = "r1")

    @Test fun editingMetadataKeepsKeyButReplacingAudioInvalidatesIt() {
        val key = song.referenceKey()
        assertEquals("cb2c8129a81a2b9f0aad3e252306172b71610ecafda0fe0198608f0c49680b59", key)
        assertEquals(key, song.copy(title = "Outro título", favorite = true).referenceKey())
        for (changed in listOf(song.copy(revision = "r2"), song.copy(local = "file:///different"),
            song.copy(bytes = 42), song.copy(source = "different"), song.copy(checksum = 123),
            song.copy(savedRevision = "download-1"))) {
            assertNotEquals(key, changed.referenceKey())
            assertFalse(song.sameReference(changed))
        }
    }

    @Test fun largeCatalogHashesOnlyNewOrChangedLocalAudio() = runBlocking {
        val original = List(5_000) { song.copy(id = "track-$it") }
        val hashed = mutableListOf<String>()
        val hashRow: (Song) -> String = { row -> hashed.add(row.id); row.referenceKey() }
        val first = RecognitionCatalog.Empty.update(original, hashRow)
        assertEquals(5_000, hashed.size)

        hashed.clear()
        val updated = original.asReversed().map { it.copy(title = "Novo ${it.id}", count = 2, art = "capa", favorite = true) }
        val metadataOnly = first.update(updated, hashRow)
        assertTrue(hashed.isEmpty())
        assertEquals(first.byKey.keys, metadataOnly.byKey.keys)
        assertEquals(updated, metadataOnly.byKey.values.toList())

        val changed = updated.first().copy(revision = "r2")
        val missing = updated[1].copy(local = "")
        val added = updated.first().copy(id = "added")
        val edited = metadataOnly.update(listOf(changed, missing, added) + updated.drop(2), hashRow)
        assertEquals(listOf(changed.id, added.id), hashed)
        assertFalse(updated.first().referenceKey() in edited.byKey)
        assertFalse(updated[1].referenceKey() in edited.byKey)
        assertEquals(changed, edited.byKey[changed.referenceKey()])
    }

    @Test fun selectionReusesOnlyCurrentAndAllowedSignatures() = runBlocking {
        val keep = song.copy(id = "keep")
        val excluded = song.copy(id = "excluded")
        val revoked = song.copy(id = "revoked")
        val replaced = song.copy(id = "replaced")
        val newRevision = replaced.copy(revision = "r2")
        val unreadable = song.copy(id = "unreadable")
        val changedDuringScan = song.copy(id = "changed")
        val retainedBytes = byteArrayOf(10)
        val original = mapOf(keep.referenceKey() to retainedBytes, excluded.referenceKey() to byteArrayOf(11),
            revoked.referenceKey() to byteArrayOf(12), replaced.referenceKey() to byteArrayOf(13))
        val decoded = mutableListOf<Song>()
        val progress = mutableListOf<Int>()
        var verifying = false
        val updated = updateReferences(
            listOf(keep.copy(title = "Novo título"), revoked, newRevision, unreadable, changedDuringScan)
                .associateBy(Song::referenceKey),
            original,
            validate = { row -> row.takeUnless { it.id == revoked.id || verifying && it.id == changedDuringScan.id } },
            fingerprint = { row -> decoded.add(row); if (row == unreadable) null else byteArrayOf(14) },
            onProgress = progress::add,
            onVerify = { _, _ -> verifying = true },
        )

        assertEquals(listOf(newRevision, unreadable, changedDuringScan), decoded)
        assertEquals(listOf(0, 1, 2, 3, 4), progress)
        assertEquals(setOf(keep.referenceKey(), newRevision.referenceKey()), updated.signatures.keys)
        assertSame(retainedBytes, updated.signatures[keep.referenceKey()])
        assertEquals(1, updated.reused)
        assertEquals(2, updated.unavailable)
        assertEquals(1, updated.unreadable)
    }

    @Test fun onlyCurrentDeviceCopiesAreEligible() {
        assertTrue(song.canIndex())
        assertTrue(song.copy(local = "content://media/external/audio/media/42").canIndex())
        assertTrue(song.copy(local = "content://com.android.externalstorage.documents/document/x").canIndex())
        for (hidden in listOf(song.copy(hidden = true), song.copy(trashed = true),
            song.copy(remote = "remote", savedRevision = "old"), song.copy(local = ""),
            song.copy(local = "https://example.org"), song.copy(local = "content://other.provider/x"),
            song.copy(local = "file://host/path"))) assertFalse(hidden.canIndex())
    }

    @Test fun closeScoresNeverChooseByCatalogOrder() {
        val x = AcousticMatch("x", 800, 82)
        assertNull(confidentMatch(emptyList()))
        assertNull(confidentMatch(listOf(x, AcousticMatch("y", 0, 79))))
        assertEquals(x, confidentMatch(listOf(x, AcousticMatch("y", 0, 65))))
    }

    @Test fun signaturesAreIsolatedSurviveRestartAndCanBeRemoved() = runBlocking {
        val first = RecognitionIndex(temp.root, "perfil privado")
        val second = RecognitionIndex(temp.root, "perfil 2")
        val key = song.referenceKey()
        first.replace(mapOf(key to byteArrayOf(1, 2, 3))) { true }
        assertTrue(second.read().isEmpty())
        val file = temp.root.listFiles()!!.single()
        for (text in listOf(song.id, song.source, song.title, song.local, "perfil privado"))
            assertFalse(text in file.name + file.readText())
        assertArrayEquals(byteArrayOf(1, 2, 3), RecognitionIndex(temp.root, "perfil privado").read()[key])
        second.replace(mapOf(key to byteArrayOf(4))) { true }
        first.clear()
        assertTrue(first.read().isEmpty())
        assertArrayEquals(byteArrayOf(4), second.read()[key])
    }

    @Test fun incompleteOrDisallowedReplacementKeepsPreviousIndex() = runBlocking {
        val store = RecognitionIndex(temp.root, "local")
        val key = song.referenceKey()
        store.replace(mapOf(key to byteArrayOf(7))) { true }
        var checks = 0
        assertTrue(runCatching { store.replace(mapOf(key to byteArrayOf(3))) { ++checks == 1 } }.isFailure)
        assertTrue(runCatching { store.replace(mapOf(key to byteArrayOf())) { true } }.isFailure)
        val oversized = (0..50).associate { song.copy(id = it.toString()).referenceKey() to byteArrayOf(4) }
        assertTrue(runCatching { store.replace(oversized) { true } }.isFailure)
        assertTrue(runCatching { store.clear { false } }.isFailure)
        assertArrayEquals(byteArrayOf(7), store.read()[key])
        temp.root.listFiles()!!.single().writeBytes(byteArrayOf(1, 2))
        assertTrue(runCatching { store.read() }.isFailure)
    }

    @Test fun syntheticNoiseSurvivesStorageAndOffsetSearch() = runBlocking {
        val store = RecognitionIndex(temp.root, "local")
        val random = java.util.Random(11025)
        val pcm = FloatArray(11025 * 24) { random.nextFloat() - 0.5f }
        store.replace(mapOf(song.referenceKey() to AcousticMatcher.fingerprint(pcm))) { true }
        val sample = pcm.copyOfRange(7 * 11025, 17 * 11025)
        val hit = requireNotNull(confidentMatch(AcousticMatcher.identify(sample, store.read())))
        assertEquals(song.referenceKey(), hit.id)
        assertTrue(kotlin.math.abs(hit.offsetMs - 7000L) < 120L)
        assertTrue(AcousticMatcher.identify(FloatArray(110250), store.read()).isEmpty())
    }
}
