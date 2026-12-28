package app.ouvira

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

// Persistência das filas nomeadas: ida e volta, isolamento por perfil, recusas sem gravação,
// arquivo danificado preservado e troca numa única gravação.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MultiQueueStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val damaged = "As filas salvas não puderam ser lidas. Nada foi alterado."
    private val stale = "Esta fila mudou. Atualize a lista e tente de novo."
    private val treino = Checkpoint(ids = listOf("T1"), current = 0, position = 0, shuffle = false, repeat = 0)
    private val viagem = Checkpoint(ids = listOf("V1"), current = 0, position = 0, shuffle = false, repeat = 0)

    @Before fun clearStoredQueues() {
        context.noBackupFilesDir.resolve("ouvira-multiqueue").deleteRecursively()
    }

    @Test fun roundTripKeepsEveryPlaybackDetailAndStaysInItsProfile() = runBlocking {
        val store = MultiQueueStore(context, "local")
        assertEquals(MultiQueueState(), store.read())
        val inUse = Checkpoint(
            ids = listOf("A", "B", "A"),
            current = 2,
            position = 4_200,
            shuffle = true,
            repeat = 2,
            localOnlyIds = listOf("B"),
        )
        val state = store.change { it.createQueue("  Viagem ", inUse, now = 10, newId = "v1") }
        assertEquals(state, store.read())
        assertEquals("v1", store.read().active)
        assertEquals("Viagem", store.read().queues.single().name)
        assertEquals(inUse, store.read().queues.single().queue)
        assertEquals(state, MultiQueueStore(context, "local").read())
        assertEquals(MultiQueueState(), MultiQueueStore(context, "tv").read())
    }

    @Test fun refusedChangesWriteNothing() = runBlocking {
        val store = MultiQueueStore(context, "local")
        store.change { it.createQueue("Viagem", viagem, now = 1, newId = "v") }
        val before = store.read()
        assertEquals(
            "Já existe uma fila com este nome.",
            refusalOf { store.change { it.createQueue("viagem", treino, now = 2, newId = "t") } },
        )
        assertEquals(before, store.read())
    }

    @Test fun staleTargetsAreRefusedAndNothingIsWritten() = runBlocking {
        val store = MultiQueueStore(context, "local")
        store.change { it.createQueue("Viagem", viagem, now = 1, newId = "v") }
        val old = store.read().queues.single()
        store.change { it.renameQueue(old, "Estrada") }
        val before = store.read()
        assertEquals(stale, refusalOf { store.change { it.renameQueue(old, "Outra") } })
        assertEquals(stale, refusalOf { store.change { it.deleteQueue(old) } })
        assertEquals(before, store.read())
    }

    @Test fun renameAndDeletePersistAndDeleteKeepsTheOtherQueues() = runBlocking {
        val store = MultiQueueStore(context, "local")
        store.change { it.createQueue("Viagem", viagem, now = 1, newId = "v") }
        store.change { it.createQueue("Treino", treino, now = 2, newId = "t") }
        val viagemRecord = store.read().queues.first { it.id == "v" }
        store.change { it.renameQueue(viagemRecord, "Estrada") }
        assertEquals("Estrada", store.read().queues.first { it.id == "v" }.name)
        val treinoRecord = store.read().queues.first { it.id == "t" }
        val after = store.change { it.deleteQueue(treinoRecord) }
        assertEquals(listOf("v"), after.queues.map { it.id })
        assertNull(store.read().active)
    }

    @Test fun switchSavesTheOutgoingQueueAndKeepsTheTargetContentInOneWrite() = runBlocking {
        val store = MultiQueueStore(context, "local")
        store.change { it.createQueue("Treino", treino, now = 1, newId = "t") }
        store.change { it.createQueue("Viagem", viagem, now = 2, newId = "v") }
        val inUse = Checkpoint(ids = listOf("X1", "X2"), current = 1, position = 300, shuffle = false, repeat = 1)
        val target = store.read().queues.first { it.id == "t" }
        val after = store.change { it.switchTo(target, inUse, emptySet(), now = 3, newId = "auto") }
        assertEquals(after, store.read())
        assertEquals("t", after.active)
        assertEquals(treino, after.queues.first { it.id == "t" }.queue)
        val copy = after.queues.single { it.automatic }
        assertEquals("Fila anterior", copy.name)
        assertEquals(inUse, copy.queue)
        assertEquals(3L, copy.savedAt)
    }

    @Test fun damagedFileIsKeptAndBlocksEveryChange() = runBlocking {
        val store = MultiQueueStore(context, "local")
        val file = multiQueueFile(context, "local")
        file.parentFile!!.mkdirs()
        val text = "{\"version\":2,\"queues\":[]}"
        file.writeText(text)
        assertEquals(damaged, ioFailure { store.read() })
        assertEquals(damaged, ioFailure { store.change { MultiQueueState() } })
        assertEquals(text, file.readText())
    }

    @Test fun activeQueueMustExistInTheStoredFile() = runBlocking {
        val store = MultiQueueStore(context, "local")
        val file = multiQueueFile(context, "local")
        file.parentFile!!.mkdirs()
        file.writeText(encodeMultiQueueState(MultiQueueState(active = "missing", queues = emptyList())))
        assertEquals(damaged, ioFailure { store.read() })
    }

    @Test(expected = IllegalArgumentException::class)
    fun profileIdCannotEscapeItsFolder() {
        MultiQueueStore(context, "../escape")
    }

    private suspend fun refusalOf(block: suspend () -> Unit): String {
        try {
            block()
        } catch (refusal: MultiQueueRefusal) {
            return refusal.message.orEmpty()
        }
        throw AssertionError("Era esperada uma recusa")
    }

    private suspend fun ioFailure(block: suspend () -> Unit): String {
        try {
            block()
        } catch (failure: IOException) {
            return failure.message.orEmpty()
        }
        throw AssertionError("Era esperada uma falha de leitura")
    }
}
