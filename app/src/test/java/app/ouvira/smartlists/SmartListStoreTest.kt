package app.ouvira

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SmartListStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun store(profile: String = "local") = SmartListStore(context, profile)

    @Test fun roundTripsAllRulesAndKeepsTheIdAcrossEdits() = runBlocking {
        val rules = SmartListRules(artist = "João", album = "Água", query = "Rio",
            favorites = true, offline = true, recent = true, littleListening = true,
            minMinutes = 3, maxMinutes = 6, origin = SmartListOrigin.DRIVE,
            order = SmartListOrder.LEAST_PLAYED, limit = 12)
        val original = store().save(null, "  Sertão  ", rules)
        assertEquals("Sertão", original.name)
        assertEquals(listOf(original), store().read())
        assertEquals(rules, store().read().single().rules)

        val edited = store().save(original, "Chuva", SmartListRules())
        assertEquals(original.id, edited.id)
        assertEquals(listOf(edited), store().read())
        assertTrue(runCatching { store().save(original, "Versão antiga", rules) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { store().delete(original) }.exceptionOrNull() is IOException)
        store().delete(edited)
        assertTrue(store().read().isEmpty())
    }

    @Test fun sameNamesAreIndependentAcrossListsAndProfiles() = runBlocking {
        val normal = SmartListRules()
        val first = store().save(null, "Favoritas", normal)
        val second = store().save(null, "Favoritas", normal)
        val other = store("tv").save(null, "Favoritas", normal)
        assertNotEquals(first.id, second.id)
        assertEquals(setOf(first, second), store().read().toSet())
        assertEquals(listOf(other), store("tv").read())
        store().delete(first)
        assertEquals(listOf(second), store().read())
        assertEquals(listOf(other), store("tv").read())
    }

    @Test fun simultaneousCreationsDoNotDiscardEachOther() = runBlocking {
        val results = (1..8).map { number ->
            async { store().save(null, "Playlist $number", SmartListRules(limit = number)) }
        }.awaitAll()
        assertEquals(results.toSet(), store().read().toSet())
    }

    @Test fun malformedStoreIsPreservedAndCannotBeOverwrittenByCreate() = runBlocking {
        val prefs = context.getSharedPreferences("ouvira_smartlists", Context.MODE_PRIVATE)
        val damaged = """{"version":2,"lists":[]}"""
        check(prefs.edit().putString("local", damaged).commit())
        assertTrue(runCatching { store().read() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { store().save(null, "Nova", SmartListRules()) }.exceptionOrNull() is IOException)
        assertEquals(damaged, prefs.getString("local", null))
        assertTrue(store("tv").read().isEmpty())
    }
}
