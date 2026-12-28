package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

// Regras puras das filas nomeadas: nomes, validação, vínculo com a fila em uso, troca com
// salvamento automático, limites e recusas. A gravação em disco é testada em MultiQueueStoreTest.

private fun mqQueue(
    vararg ids: String,
    current: Int = 0,
    position: Long = 0,
    shuffle: Boolean = false,
    repeat: Int = 0,
    local: List<String> = emptyList(),
) = Checkpoint(
    ids = ids.toList(),
    current = current,
    position = position,
    shuffle = shuffle,
    repeat = repeat,
    localOnlyIds = local,
)

private fun mqRecord(id: String, name: String, vararg ids: String, savedAt: Long = 1, automatic: Boolean = false) =
    NamedQueue(id, name, savedAt, mqQueue(*ids), automatic)

private fun mqRefusal(block: () -> Unit): String {
    try {
        block()
    } catch (refusal: MultiQueueRefusal) {
        return refusal.message.orEmpty()
    }
    fail("Era esperada uma recusa")
    return ""
}

class MultiQueueRulesTest {
    @Test fun namesAreTrimmedAndLimitedToTheNameSize() {
        assertEquals("Viagem", cleanMultiQueueName("  Viagem  "))
        assertNull(cleanMultiQueueName("   "))
        val longest = "x".repeat(MULTI_QUEUE_NAME_LIMIT)
        assertEquals(longest, cleanMultiQueueName(longest))
        assertNull(cleanMultiQueueName(longest + "x"))
    }

    @Test fun namesIgnoreCaseAndAccentsWhenCheckingDuplicates() {
        val queues = listOf(mqRecord("a", "Músicas da viagem"))
        assertTrue(multiQueueNameTaken(queues, "musicas DA Viagem"))
        assertFalse(multiQueueNameTaken(queues, "musicas da viagem 2"))
        assertFalse(multiQueueNameTaken(queues, "Músicas da viagem", exceptId = "a"))
        assertEquals("Fila anterior (2)", uniqueMultiQueueName("Fila anterior", listOf(mqRecord("a", "Fila anterior"))))
        assertEquals(
            "Fila anterior (3)",
            uniqueMultiQueueName(
                "Fila anterior",
                listOf(mqRecord("a", "Fila anterior"), mqRecord("b", "fila ANTERIOR (2)")),
            ),
        )
    }

    @Test fun trackStateFollowsPermissionThenLocalCopyThenStreaming() {
        assertEquals(
            TrackState.MISSING,
            trackState(present = false, permitted = false, strictLocal = false, localCopy = true, streamable = true),
        )
        assertEquals(
            TrackState.FORBIDDEN,
            trackState(present = true, permitted = false, strictLocal = false, localCopy = true, streamable = true),
        )
        assertEquals(
            TrackState.UNAVAILABLE,
            trackState(present = true, permitted = true, strictLocal = true, localCopy = false, streamable = true),
        )
        assertEquals(
            TrackState.READY,
            trackState(present = true, permitted = true, strictLocal = true, localCopy = true, streamable = false),
        )
        assertEquals(
            TrackState.READY,
            trackState(present = true, permitted = true, strictLocal = false, localCopy = false, streamable = true),
        )
        assertEquals(
            TrackState.READY,
            trackState(present = true, permitted = true, strictLocal = false, localCopy = true, streamable = false),
        )
        assertEquals(
            TrackState.UNAVAILABLE,
            trackState(present = true, permitted = true, strictLocal = false, localCopy = false, streamable = false),
        )
    }

    @Test fun blockMessageNamesEachProblemAndKeepsTheCurrentQueue() {
        val review = reviewStates(
            listOf(TrackState.READY, TrackState.MISSING, TrackState.MISSING, TrackState.FORBIDDEN),
        )
        assertFalse(review.ready)
        assertEquals(
            "A fila «Viagem» não foi carregada: 2 faixas ausentes; 1 faixa proibida neste perfil. Sua fila atual foi mantida.",
            review.blockMessage("Viagem"),
        )
        assertTrue(reviewStates(listOf(TrackState.READY, TrackState.READY)).ready)
    }

    @Test fun createKeepsOrderOccurrencesPositionModesAndLocalFlags() {
        val inUse = mqQueue("A", "B", "A", current = 2, position = 4_200, shuffle = true, repeat = 2, local = listOf("B"))
        val state = MultiQueueState().createQueue("  Viagem ", inUse, now = 10, newId = "v1")
        val saved = state.queues.single()
        assertEquals("v1", state.active)
        assertEquals("Viagem", saved.name)
        assertEquals(10L, saved.savedAt)
        assertFalse(saved.automatic)
        assertEquals(inUse, saved.queue)
        assertEquals(saved, state.linkedQueue(listOf("A", "B", "A"), emptySet()))
    }

    @Test fun createRefusesBlankAndDuplicateNames() {
        val state = MultiQueueState(active = null, queues = listOf(mqRecord("v", "Viagem", "V1")))
        assertEquals(
            "Use de 1 a 40 caracteres no nome.",
            mqRefusal { state.createQueue("   ", mqQueue("A"), now = 1, newId = "n") },
        )
        assertEquals(
            "Já existe uma fila com este nome.",
            mqRefusal { state.createQueue("viagem", mqQueue("A"), now = 1, newId = "n") },
        )
    }

    @Test fun linkedQueueNeedsTheExactOrderOrTheOwnerTag() {
        val saved = mqRecord("v1", "Viagem", "A", "B", "A")
        val state = MultiQueueState(active = "v1", queues = listOf(saved))
        assertEquals(saved, state.linkedQueue(listOf("A", "B", "A"), emptySet()))
        assertNull(state.linkedQueue(listOf("A", "A", "B"), emptySet()))
        assertEquals(saved, state.linkedQueue(listOf("A", "A", "B"), setOf("v1")))
        assertNull(MultiQueueState(active = null, queues = listOf(saved)).linkedQueue(listOf("A", "B", "A"), setOf("v1")))
    }

    @Test fun updateWritesOnlyWhileLinkedAndRefusesAReplacedQueue() {
        val saved = mqRecord("v1", "Viagem", "A", "B")
        val state = MultiQueueState(active = "v1", queues = listOf(saved))
        val replaced = mqRefusal { state.updateQueue(saved, mqQueue("C", "D"), emptySet(), now = 50) }
        assertTrue(replaced.startsWith("A fila em uso mudou fora desta tela"))
        assertEquals(
            "Esta fila mudou. Atualize a lista e tente de novo.",
            mqRefusal { state.updateQueue(mqRecord("v1", "Viagem", "A"), mqQueue("A"), setOf("v1"), now = 50) },
        )
        val edited = state.updateQueue(saved, mqQueue("A", "B", "C"), setOf("v1"), now = 50)
        assertEquals(listOf("A", "B", "C"), edited.queues.single().queue.ids)
        assertEquals(50L, edited.queues.single().savedAt)
        assertEquals("v1", edited.active)
    }

    @Test fun switchSavesAReplacedQueueAsAnAutomaticCopyAndActivatesTheTarget() {
        val target = mqRecord("t", "Treino", "T1", "T2")
        val state = MultiQueueState(active = null, queues = listOf(target))
        val replacedInUse = mqQueue("X1", "X2", "X1")
        val switched = state.switchTo(target, replacedInUse, emptySet(), now = 99, newId = "auto")
        val copy = switched.queues.first { it.id == "auto" }
        assertEquals("t", switched.active)
        assertTrue(copy.automatic)
        assertEquals("Fila anterior", copy.name)
        assertEquals(replacedInUse, copy.queue)
        assertEquals(target, switched.queues.first { it.id == "t" })
    }

    @Test fun switchToTheQueueAlreadyInUseIsRefused() {
        val saved = mqRecord("v1", "Viagem", "A", "B")
        val state = MultiQueueState(active = "v1", queues = listOf(saved))
        assertEquals(
            "Esta fila já está em uso. Para salvar alterações feitas nela, use Atualizar.",
            mqRefusal { state.switchTo(saved, mqQueue("A", "B"), emptySet(), now = 5, newId = "x") },
        )
    }

    @Test fun staleTargetIsRefusedBeforeAnythingChanges() {
        val saved = mqRecord("t", "Treino", "T1")
        val state = MultiQueueState(active = null, queues = listOf(saved))
        assertEquals(
            "Esta fila mudou. Atualize a lista e tente de novo.",
            mqRefusal { state.switchTo(mqRecord("t", "Treino", "T2"), mqQueue("X"), emptySet(), now = 1, newId = "n") },
        )
    }

    @Test fun linkedOutgoingQueueIsSavedInItsOwnSlotWithoutAnAutomaticCopy() {
        val viagem = mqRecord("v1", "Viagem", "A", "B")
        val treino = mqRecord("t", "Treino", "T1")
        val state = MultiQueueState(active = "v1", queues = listOf(viagem, treino))
        val switched = state.switchTo(treino, mqQueue("A", "B", "C"), setOf("v1"), now = 7, newId = "auto")
        assertEquals(listOf("v1", "t"), switched.queues.map { it.id })
        assertEquals(listOf("A", "B", "C"), switched.queues.first { it.id == "v1" }.queue.ids)
        assertEquals(7L, switched.queues.first { it.id == "v1" }.savedAt)
        assertEquals("t", switched.active)
        assertTrue(switched.queues.none { it.automatic })
    }

    @Test fun oldestAutomaticCopyLeavesFirstWhenTheLimitIsReachedAndTheTargetStays() {
        val autos = (1..MULTI_QUEUE_AUTO_LIMIT).map {
            NamedQueue("a$it", "Auto $it", it.toLong(), mqQueue("A$it"), automatic = true)
        }
        val target = mqRecord("t", "Treino", "T1")
        val state = MultiQueueState(active = null, queues = autos + target)
        val switched = state.switchTo(target, mqQueue("X"), emptySet(), now = 100, newId = "n")
        val ids = switched.queues.map { it.id }
        assertFalse("a1" in ids)
        assertTrue("a2" in ids)
        assertTrue("t" in ids)
        assertEquals(MULTI_QUEUE_AUTO_LIMIT, switched.queues.count { it.automatic })
        assertEquals("Fila anterior", switched.queues.first { it.id == "n" }.name)
        assertEquals("t", switched.active)
    }

    @Test fun twentyNamedQueuesBlockNewOnesWithoutRemovingAny() {
        val named = (1..MULTI_QUEUE_LIMIT).map { NamedQueue("q$it", "Fila $it", it.toLong(), mqQueue("A$it")) }
        val state = MultiQueueState(active = null, queues = named)
        val full = "Você já tem 20 filas salvas. Exclua uma para trocar sem perder a fila em uso."
        assertEquals(full, mqRefusal { state.switchTo(named.first(), mqQueue("X"), emptySet(), now = 9, newId = "n") })
        assertEquals(full, mqRefusal { state.createQueue("Nova", mqQueue("X"), now = 9, newId = "n") })
        assertEquals(named, state.queues)
    }

    @Test fun storabilityRejectsEmptyOversizedAndInvalidPositions() {
        assertEquals("Sua fila está vazia.", storabilityProblem(mqQueue()))
        assertEquals("A posição desta fila não pode ser salva.", storabilityProblem(mqQueue("A", current = 1)))
        assertEquals("A posição desta fila não pode ser salva.", storabilityProblem(mqQueue("A", position = -1)))
        assertEquals("A posição desta fila não pode ser salva.", storabilityProblem(mqQueue("A", repeat = 3)))
        val huge = Checkpoint(
            ids = List(MULTI_QUEUE_TRACK_LIMIT + 1) { "t$it" },
            current = 0,
            position = 0,
            shuffle = false,
            repeat = 0,
        )
        assertEquals("Esta fila tem 5001 faixas. O limite para salvar é 5000.", storabilityProblem(huge))
        assertNull(storabilityProblem(mqQueue("A", "B", current = 1, position = 10, repeat = 2)))
    }

    @Test fun renameMakesAutomaticCopiesNamedAndRefusesDuplicates() {
        val auto = NamedQueue("a", "Fila anterior", 5, mqQueue("A"), automatic = true)
        val other = mqRecord("o", "Treino", "T")
        val state = MultiQueueState(active = null, queues = listOf(auto, other))
        val renamed = state.renameQueue(auto, "  Viagem  ").queues.first { it.id == "a" }
        assertEquals("Viagem", renamed.name)
        assertFalse(renamed.automatic)
        assertEquals("Já existe uma fila com este nome.", mqRefusal { state.renameQueue(auto, "treino") })
    }

    @Test fun deleteKeepsOtherQueuesAndClearsActiveOnlyWhenItWasTheActiveOne() {
        val a = mqRecord("a", "A", "A1")
        val b = mqRecord("b", "B", "B1")
        val deleted = MultiQueueState(active = "a", queues = listOf(a, b)).deleteQueue(a)
        assertNull(deleted.active)
        assertEquals(listOf(b), deleted.queues)
        assertEquals("b", MultiQueueState(active = "b", queues = listOf(a, b)).deleteQueue(a).active)
    }
}
