package app.ouvira

// Filas nomeadas por perfil (Ouvira 0.6.0). Este arquivo não usa Android: as regras são
// testadas no JVM. Uma fila guarda um Checkpoint completo: ordem, ocorrências repetidas
// (A-B-A), posição, aleatório, repetição e faixas estritamente locais.
// Ela é separada das sessões salvas: sessões são instantâneos pontuais; filas nomeadas
// são listas que a pessoa renomeia, atualiza e alterna.

internal const val MULTI_QUEUE_LIMIT = 20
internal const val MULTI_QUEUE_AUTO_LIMIT = 5
internal const val MULTI_QUEUE_TRACK_LIMIT = 5000
internal const val MULTI_QUEUE_NAME_LIMIT = 40
internal const val MULTI_QUEUE_AUTO_NAME = "Fila anterior"
// Player.REPEAT_MODE_OFF = 0, REPEAT_MODE_ONE = 1, REPEAT_MODE_ALL = 2.
internal const val MULTI_QUEUE_REPEAT_MAX = 2

internal data class NamedQueue(
    val id: String,
    val name: String,
    val savedAt: Long,
    val queue: Checkpoint,
    val automatic: Boolean = false,
)

// active: id da fila salva que corresponde à fila em uso (ou cuja marca as faixas ainda carregam).
internal data class MultiQueueState(
    val active: String? = null,
    val queues: List<NamedQueue> = emptyList(),
)

// Mensagem já em português. Quando a regra recusa, nada é gravado nem trocado.
internal class MultiQueueRefusal(message: String) : Exception(message)

internal enum class TrackState { READY, MISSING, FORBIDDEN, UNAVAILABLE }

internal data class QueueReview(
    val missing: Int = 0,
    val forbidden: Int = 0,
    val unavailable: Int = 0,
) {
    val ready: Boolean get() = missing == 0 && forbidden == 0 && unavailable == 0
}

private val staleMessage = "Esta fila mudou. Atualize a lista e tente de novo."
private val sameNameMessage = "Já existe uma fila com este nome."
private val nameSizeMessage = "Use de 1 a $MULTI_QUEUE_NAME_LIMIT caracteres no nome."
private val fullMessage =
    "Você já tem $MULTI_QUEUE_LIMIT filas salvas. Exclua uma para trocar sem perder a fila em uso."
private val replacedMessage =
    "A fila em uso mudou fora desta tela. Para não substituir esta fila, crie uma nova a partir da fila em uso."
private val alreadyInUseMessage =
    "Esta fila já está em uso. Para salvar alterações feitas nela, use Atualizar."

internal fun cleanMultiQueueName(raw: String): String? =
    raw.trim().takeIf { it.isNotEmpty() && it.length <= MULTI_QUEUE_NAME_LIMIT }

// Comparação sem maiúsculas e sem acentos, igual à busca do app.
internal fun multiQueueNameTaken(queues: List<NamedQueue>, name: String, exceptId: String? = null): Boolean {
    val key = name.folded()
    return queues.any { it.id != exceptId && it.name.folded() == key }
}

internal fun uniqueMultiQueueName(base: String, queues: List<NamedQueue>): String {
    if (!multiQueueNameTaken(queues, base)) return base
    var number = 2
    while (multiQueueNameTaken(queues, "$base ($number)")) number++
    return "$base ($number)"
}

// Uma fila só é guardada se não estiver vazia, couber no limite e tiver posição válida.
internal fun storabilityProblem(queue: Checkpoint): String? = when {
    queue.ids.isEmpty() -> "Sua fila está vazia."
    queue.ids.size > MULTI_QUEUE_TRACK_LIMIT ->
        "Esta fila tem ${queue.ids.size} faixas. O limite para salvar é $MULTI_QUEUE_TRACK_LIMIT."
    queue.current !in queue.ids.indices || queue.position < 0 || queue.repeat !in 0..MULTI_QUEUE_REPEAT_MAX ->
        "A posição desta fila não pode ser salva."
    else -> null
}

// present: a faixa existe na biblioteca do perfil. permitted: o perfil pode ouvi-la agora
// (acesso e controle parental). strictLocal: só pode tocar a cópia do aparelho.
// streamable: há caminho online válido (Drive com a conta conectada ou documento SAF).
internal fun trackState(
    present: Boolean,
    permitted: Boolean,
    strictLocal: Boolean,
    localCopy: Boolean,
    streamable: Boolean,
): TrackState = when {
    !present -> TrackState.MISSING
    !permitted -> TrackState.FORBIDDEN
    strictLocal -> if (localCopy) TrackState.READY else TrackState.UNAVAILABLE
    localCopy || streamable -> TrackState.READY
    else -> TrackState.UNAVAILABLE
}

internal fun reviewStates(states: Collection<TrackState>): QueueReview = QueueReview(
    missing = states.count { it == TrackState.MISSING },
    forbidden = states.count { it == TrackState.FORBIDDEN },
    unavailable = states.count { it == TrackState.UNAVAILABLE },
)

internal fun QueueReview.blockMessage(name: String): String {
    val parts = buildList<String> {
        if (missing > 0) add(if (missing == 1) "1 faixa ausente" else "$missing faixas ausentes")
        if (forbidden > 0) add(if (forbidden == 1) "1 faixa proibida neste perfil" else "$forbidden faixas proibidas neste perfil")
        if (unavailable > 0) add(if (unavailable == 1) "1 faixa indisponível" else "$unavailable faixas indisponíveis")
    }
    return "A fila «$name» não foi carregada: ${parts.joinToString("; ")}. Sua fila atual foi mantida."
}

// A fila em uso pertence a uma fila salva quando tem a mesma ordem exata (inclusive as
// repetições A-B-A) ou quando algumas faixas ainda carregam a marca dessa fila (edições
// feitas no player). Uma substituição completa chega sem a marca e não se vincula.
internal fun MultiQueueState.linkedQueue(inUse: List<String>, owners: Set<String>): NamedQueue? {
    val record = active?.let { id -> queues.firstOrNull { it.id == id } } ?: return null
    return record.takeIf { it.queue.ids == inUse || it.id in owners }
}

internal fun MultiQueueState.createQueue(name: String, inUse: Checkpoint, now: Long, newId: String): MultiQueueState {
    val clean = cleanMultiQueueName(name) ?: throw MultiQueueRefusal(nameSizeMessage)
    if (multiQueueNameTaken(queues, clean)) throw MultiQueueRefusal(sameNameMessage)
    if (queues.size >= MULTI_QUEUE_LIMIT) throw MultiQueueRefusal(fullMessage)
    storabilityProblem(inUse)?.let { throw MultiQueueRefusal(it) }
    return copy(active = newId, queues = queues + NamedQueue(newId, clean, now, inUse))
}

// Atualizar só vale para a fila que está vinculada à fila em uso. Se a fila foi substituída
// fora desta tela, a versão salva não é tocada.
internal fun MultiQueueState.updateQueue(
    target: NamedQueue,
    inUse: Checkpoint,
    owners: Set<String>,
    now: Long,
): MultiQueueState {
    val stored = stored(target)
    storabilityProblem(inUse)?.let { throw MultiQueueRefusal(it) }
    if (linkedQueue(inUse.ids, owners)?.id != stored.id) throw MultiQueueRefusal(replacedMessage)
    return replaceRecord(stored.copy(savedAt = now, queue = inUse))
}

// Renomear uma fila automática a torna uma fila comum, que não será removida automaticamente.
internal fun MultiQueueState.renameQueue(target: NamedQueue, name: String): MultiQueueState {
    val stored = stored(target)
    val clean = cleanMultiQueueName(name) ?: throw MultiQueueRefusal(nameSizeMessage)
    if (multiQueueNameTaken(queues, clean, exceptId = stored.id)) throw MultiQueueRefusal(sameNameMessage)
    return replaceRecord(stored.copy(name = clean, automatic = false))
}

// Excluir a fila salva não mexe no player nem nos arquivos de música.
internal fun MultiQueueState.deleteQueue(target: NamedQueue): MultiQueueState {
    val stored = stored(target)
    return copy(
        active = active.takeUnless { it == stored.id },
        queues = queues.filterNot { it.id == stored.id },
    )
}

// Troca de fila numa só gravação: guarda a fila que sai e marca a escolhida como ativa.
// A escolhida precisa ser exatamente a que foi validada (stale check) e não pode ser a
// que já toca. O conteúdo da fila escolhida nunca é alterado por esta troca.
internal fun MultiQueueState.switchTo(
    target: NamedQueue,
    inUse: Checkpoint?,
    owners: Set<String>,
    now: Long,
    newId: String,
): MultiQueueState {
    val stored = stored(target)
    val outgoing = inUse?.takeIf { it.ids.isNotEmpty() }
    if (outgoing != null && linkedQueue(outgoing.ids, owners)?.id == stored.id) {
        throw MultiQueueRefusal(alreadyInUseMessage)
    }
    val saved = if (outgoing == null) this else keepOutgoing(outgoing, owners, now, newId, stored.id)
    return saved.copy(active = stored.id)
}

// Fila que sai: se estiver vinculada, a própria fila salva é atualizada. Caso contrário
// entra como cópia automática nova. Filas nomeadas nunca são removidas para abrir espaço;
// só as automáticas, da mais antiga para a mais nova, e nunca a fila escolhida.
private fun MultiQueueState.keepOutgoing(
    inUse: Checkpoint,
    owners: Set<String>,
    now: Long,
    newId: String,
    protectedId: String,
): MultiQueueState {
    storabilityProblem(inUse)?.let { throw MultiQueueRefusal(it) }
    linkedQueue(inUse.ids, owners)?.let { linked ->
        return replaceRecord(linked.copy(savedAt = now, queue = inUse))
    }
    var kept = queues
    while (kept.count { it.automatic } >= MULTI_QUEUE_AUTO_LIMIT || kept.size >= MULTI_QUEUE_LIMIT) {
        val oldest = kept.filter { it.automatic && it.id != protectedId }.minByOrNull { it.savedAt }
            ?: throw MultiQueueRefusal(fullMessage)
        kept = kept.filterNot { it.id == oldest.id }
    }
    val record = NamedQueue(newId, uniqueMultiQueueName(MULTI_QUEUE_AUTO_NAME, kept), now, inUse, automatic = true)
    return copy(queues = kept + record)
}

private fun MultiQueueState.stored(target: NamedQueue): NamedQueue =
    queues.firstOrNull { it.id == target.id }?.takeIf { it == target } ?: throw MultiQueueRefusal(staleMessage)

private fun MultiQueueState.replaceRecord(record: NamedQueue): MultiQueueState =
    copy(queues = queues.map { if (it.id == record.id) record else it })
