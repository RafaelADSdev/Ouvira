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
        assertEquals(key, song.copy(title = "Outro título", favorite = true).referenceKey())
        for (changed in listOf(song.copy(revision = "r2"), song.copy(local = "file:///different"),
            song.copy(bytes = 42), song.copy(source = "different"), song.copy(checksum = 123))) {
            assertNotEquals(key, changed.referenceKey())
        }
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
