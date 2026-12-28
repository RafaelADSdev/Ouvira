package app.ouvira

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.ouvira.access.AccessStore
import app.ouvira.access.SourceBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DuplicateLibraryTest {
    private val app get() = ApplicationProvider.getApplicationContext<Ouvira>()
    private val prefs get() = app.getSharedPreferences("ouvira_duplicates", Context.MODE_PRIVATE)

    @Before fun clean() {
        runBlocking(Dispatchers.IO) { app.db.clearAllTables() }
        prefs.edit().clear().commit()
        unblock()
    }
    @After fun close() { unblock(); app.scope.cancel(); app.db.close() }
    private fun unblock() = AccessStore.get(app).update { copy(blocks = blocks.filterNot { it.id == "duplicates" }) }

    private fun file(name: String, content: String) = File(app.cacheDir, name).apply { writeText(content) }
    private fun song(id: String, file: File, source: String = "pasta") = Song(id, source, "Aurora", "Lia", "Dia", "Músicas",
        file.name, "audio/mpeg", 200_000, local = Uri.fromFile(file).toString(), revision = "1", bytes = file.length(), added = 1)
    private fun save(vararg songs: Song) = runBlocking(Dispatchers.IO) { songs.forEach { app.dao.save(it) } }
    private fun find() = runBlocking { DuplicateLibrary(app, app.profiles.active).find() }

    @Test fun findsOnlyReadableAndPermittedSongsWithoutChangingThem() {
        val a = song("a", file("a.mp3", "um"))
        val b = song("b", file("b.mp3", "dois"), "restrita")
        val missing = song("c", File(app.cacheDir, "missing.mp3"))
        val otherAccount = Song("d", "drive:other@example.invalid:x", "Aurora", "Lia", "Dia", "Música", "d.mp3",
            "audio/mpeg", 200_000, remote = "d", added = 1)
        save(a, b, missing, otherAccount)
        assertEquals(setOf("a", "b"), find().single().songs.map { it.id }.toSet())
        AccessStore.get(app).update { copy(blocks = blocks + SourceBlock("duplicates", "restrita", profile = "local")) }
        assertTrue(find().isEmpty())
        assertEquals(setOf(a, b, missing, otherAccount), runBlocking { app.dao.visibleRows().toSet() })
        assertEquals("um", File(app.cacheDir, "a.mp3").readText())
    }

    @Test fun hashesUnchangedLocalFilesOnRequest() = runBlocking {
        val a = song("a", file("a.mp3", "igual"))
        val b = song("b", file("b.mp3", "igual"))
        val c = song("c", file("c.mp3", "outro"))
        save(a, b, c)
        val library = DuplicateLibrary(app, app.profiles.active)
        val group = library.find().single { it.songs.size == 3 }
        assertTrue(group.canCompareContent())
        val hashes = library.hash(group)
        assertEquals(hashes["a"]?.sha256, hashes["b"]?.sha256)
        assertNotEquals(hashes["a"]?.sha256, hashes["c"]?.sha256)
        assertEquals(ContentComparison.PARTIAL, group.compareContent(hashes))

        app.dao.save(c.copy(revision = "2"))
        assertEquals(setOf("a", "b"), library.hash(group).keys)
    }

    @Test fun neverReadsProvidersThatMayDownload() {
        val picked = song("a", File("x")).copy(local = "content://com.google.android.apps.docs.storage/document/a")
        val stale = song("b", File("y")).copy(remote = "b", savedRevision = "old")
        assertFalse(picked.onThisDevice())
        assertTrue(picked.copy(local = "content://com.android.externalstorage.documents/tree/a/document/a").onThisDevice())
        assertFalse(DuplicateGroup(DuplicateReason.SAME_TAGS, listOf(picked, stale, song("c", File("z")))).canCompareContent())
    }

    @Test fun sha256MatchesTheKnownVector() = runBlocking {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256("abc".byteInputStream()))
    }

    @Test fun decisionsBelongToTheProfileAndCanBeUndone() = runBlocking {
        val group = DuplicateGroup(DuplicateReason.SAME_TAGS, listOf(song("a", File("a")), song("b", File("b"))))
        val store = DuplicateStore(app, "local")
        store.ignore(group)
        assertTrue(group in DuplicateStore(app, "local").read())
        assertFalse(group in DuplicateStore(app, "bia").read())
        store.restore(group)
        assertFalse(group in store.read())
    }

    @Test fun damagedDecisionsArePreserved() = runBlocking {
        prefs.edit().putString("local", "{").commit()
        val group = DuplicateGroup(DuplicateReason.SAME_TAGS, listOf(song("a", File("a")), song("b", File("b"))))
        val failure = runCatching { DuplicateStore(app, "local").ignore(group) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("{", prefs.getString("local", null))
    }
}
