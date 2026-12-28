package app.ouvira

import app.ouvira.access.AccessAction
import app.ouvira.access.AccessState
import app.ouvira.access.SourceBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FriendsSelectionTest {
    private val a = Song("id-a", "pasta-a", "Águas", "Nilo", "", "Pasta", "a.mp3", "audio/mpeg",
        duration = 123_000, local = "file:///local/a.mp3")
    private val b = a.copy(id = "id-b", title = "Brisa", artist = "Lia", local = "file:///local/b.mp3")
    private val sample = """{"format":"ouvira-selection","version":1,"name":"Encontro","items":[{"title":"Águas","artist":"Nilo","album":"","durationMs":123000}]}"""

    @Test fun roundTripContainsOnlyMetadataAndPreservesOccurrences() {
        val selection = FriendsSelection("Encontro", listOf(a, b, a).map(CollectionTrack::from))
        val bytes = selection.encode()
        val json = bytes.toString(Charsets.UTF_8)
        assertFalse(json.contains(a.id))
        assertFalse(json.contains(a.source))
        assertFalse(json.contains(a.local))
        assertEquals(selection, readFriendsSelection(bytes.inputStream()))
        assertEquals(sample, FriendsSelection("Encontro", listOf(CollectionTrack.from(a))).encode().toString(Charsets.UTF_8))
        assertEquals(listOf(a.id, b.id, a.id), matchFriendsSelection(selection, LibraryIndex(listOf(a, b))).ids)
    }

    @Test fun refusesUnexpectedFieldsRepeatedKeysAndNonIntegerNumbers() {
        val rejected = listOf(
            sample.replace("\"version\":1", "\"version\":2"),
            sample.replace("\"version\":1", "\"version\":1.0"),
            sample.replace("\"version\":1", "\"version\":1,\"version\":1"),
            sample.replace("\"name\":", "\"id\":\"123\",\"name\":"),
            sample.replace("\"title\":", "\"title\":\"Outra\",\"title\":"),
            sample.replace("\"title\":", "\"url\":\"file\",\"title\":"),
            sample.replace("\"album\":\"\",", ""),
            sample.replace("\"album\":\"\"", "\"album\":null"),
            sample.replace("123000", "\"123000\""),
            sample.replace("123000", "123000.0"),
            sample.replace("123000", "123e3"),
            sample.replace("123000", "0123000"),
            sample.replace("123000", "-1"),
            sample.replace("123000", "604800001"),
            sample.replace("\"Águas\"", "\"\""),
            sample.replace("\"Águas\"", "'Águas'"),
            sample.replace("Águas", "\\qguas"),
            sample.replace("\"Águas\"", "\"\\uD800\""),
            sample + " {}",
        )
        rejected.forEach { input -> assertTrue(input, runCatching { decode(input) }.isFailure) }
        assertEquals(604_800_000L, decode(sample.replace("123000", "604800000")).tracks.single().durationMs)
    }

    @Test fun enforcesSizeAndStrictUtf8() {
        assertTrue(runCatching { decode(sample.replace("Encontro", "a".repeat(65))) }.isFailure)
        assertTrue(runCatching { decode(sample.replace("Águas", "a".repeat(201))) }.isFailure)
        val track = CollectionTrack.from(a)
        assertTrue(runCatching { FriendsSelection("Fila", emptyList()) }.isFailure)
        assertEquals(500, readFriendsSelection(FriendsSelection("Fila", List(500) { track }).encode().inputStream()).tracks.size)
        val item = sample.substringAfter('[').substringBeforeLast(']')
        assertTrue(runCatching { decode(sample.substringBefore('[') + List(501) { item }.joinToString(",", "[", "]}")) }.isFailure)
        val padded = sample + " ".repeat(FRIENDS_MAX_BYTES - sample.toByteArray(Charsets.UTF_8).size)
        assertEquals("Encontro", decode(padded).name)
        assertTrue(runCatching { decode(padded + " ") }.isFailure)
        val wide = CollectionTrack("音".repeat(200), "楽".repeat(200), "曲".repeat(200), 1)
        assertTrue(runCatching { FriendsSelection("Fila", List(500) { wide }).encode() }.isFailure)
        val invalid = sample.toByteArray(Charsets.UTF_8) + byteArrayOf(0xC3.toByte(), 0x28)
        assertTrue(runCatching { readFriendsSelection(ByteArrayInputStream(invalid)) }.isFailure)
    }

    @Test fun refusesPrivateMetadataInEachTextField() {
        val values = listOf("/sdcard/musica.mp3", "mix/faixas/minha", "../arquivo.mp3", "pasta/arquivo.mp3",
            "meu@exemplo.com", "https://exemplo.com", "ouca.exemplo.com agora", "token = privado",
            "drive:privado", "-23.550520, -46.633308", "12345678-1234-1234-1234-123456789abc")
        val labels = listOf("Encontro", "Águas", "Nilo", "\"album\":\"\"")
        for (value in values) for (label in labels) {
            val input = if (label.startsWith('"')) sample.replace(label, "\"album\":\"$value\"")
                else sample.replace(label, value)
            assertTrue(value, runCatching { decode(input) }.isFailure)
        }
    }

    @Test fun reportsMissingAndAmbiguousOccurrencesUsingGroupMatching() {
        val reference = CollectionTrack("Aguas", "", "", 125_000)
        val selection = FriendsSelection("Encontro", listOf(reference, CollectionTrack.from(b), reference))
        val unique = matchFriendsSelection(selection, LibraryIndex(listOf(a, b, a.copy(id = "hidden", hidden = true))))
        assertEquals(listOf(a.id, b.id, a.id), unique.ids)

        val other = a.copy(id = "other", artist = "Outro", duration = 0)
        val blocked = matchFriendsSelection(selection, LibraryIndex(listOf(a, other)))
        assertEquals(listOf(FriendsMatchStatus.AMBIGUOUS, FriendsMatchStatus.MISSING, FriendsMatchStatus.AMBIGUOUS),
            blocked.matches.map { it.status })
        assertNull(blocked.ids)
    }

    @Test fun respectsSourcePermissionsAndRequiresACopyInTheLocalProfile() {
        val profile = "perfil"
        val exportBlock = SourceBlock("export", a.source, profile = profile, action = AccessAction.EXPORT)
        val access = AccessState(blocks = listOf(exportBlock))
        assertTrue(access.permitsFriendsTrack(profile, a, 0L, exporting = false))
        assertFalse(access.permitsFriendsTrack(profile, a, 0L, exporting = true))
        assertTrue(access.permitsFriendsTrack("local", a, 0L, exporting = true))
        assertFalse(AccessState(damaged = true).permitsFriendsTrack(profile, a, 0L, exporting = false))
        assertFalse(access.permitsFriendsTrack(profile, a.copy(local = "", remote = "drive-id"), 0L, exporting = false))
        val timed = AccessState(blocks = listOf(exportBlock.copy(action = AccessAction.LISTEN, from = 5)))
        assertTrue(timed.permitsFriendsTrack(profile, a, 4L, exporting = false))
        assertFalse(timed.permitsFriendsTrack(profile, a, 5L, exporting = false))
    }

    private fun decode(json: String) = readFriendsSelection(json.byteInputStream(Charsets.UTF_8))
}
