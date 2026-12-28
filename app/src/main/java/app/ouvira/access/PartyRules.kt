package app.ouvira.access

/** Regras da festa, sem transporte nem player. A fila aqui nunca é a fila pessoal. */
enum class PartyMode { COLLABORATIVE, JUKEBOX, DJ, DEMOCRATIC }
enum class PartyControl { APPROVE, REORDER, PAUSE, SKIP, KICK }
enum class PartyItemStatus { WAITING, QUEUED, PLAYED, REJECTED }

/** Cada pedido é uma ocorrência: a mesma faixa pode aparecer mais de uma vez. */
data class PartyItem(val id: String, val by: String, val source: String, val track: String, val at: Long,
                     val status: PartyItemStatus)

/** [seq] cresce no aparelho do participante. Um reenvio antigo não desfaz uma mudança mais nova. */
data class PartyVote(val seq: Long, val up: Boolean)

data class PartySettings(val mode: PartyMode = PartyMode.COLLABORATIVE, val approval: Boolean = false,
                         val perPerson: Int = 3, val repeatGap: Long = 0, val skipVotes: Int = 0)

data class Party(
    val id: String, val group: String?, val host: String, val ends: Long,
    val settings: PartySettings = PartySettings(),
    /** Anfitrião reserva, o único que pode assumir a administração. */
    val backup: String? = null,
    /** Muda a cada troca de administração. Comandos de uma versão anterior são recusados. */
    val epoch: Long = 1,
    val djs: Map<String, Set<PartyControl>> = emptyMap(),
    val people: Set<String> = emptySet(), val removed: Set<String> = emptySet(),
    val open: Boolean = true, val ended: Boolean = false, val paused: Boolean = false,
    val items: List<PartyItem> = emptyList(), val current: String? = null,
    val started: Map<String, Long> = emptyMap(),
    /** Votos por pedido e participante; os de pular valem para a ocorrência em reprodução. */
    val votes: Map<String, Map<String, PartyVote>> = emptyMap(),
    val skips: Map<String, PartyVote> = emptyMap(),
    val applied: Set<String> = emptySet()
) {
    fun live(now: Long) = !ended && now < ends
    fun score(item: String) = votes[item].orEmpty().values.count { it.up }
}

sealed interface PartyChange {
    data class Join(val person: String) : PartyChange
    data class Request(val item: String, val source: String, val track: String) : PartyChange
    data class Vote(val item: String, val seq: Long, val up: Boolean = true) : PartyChange
    /** [item] é a ocorrência que a pessoa quer pular, para um voto atrasado não atingir a próxima. */
    data class VoteSkip(val item: String, val seq: Long, val up: Boolean = true) : PartyChange
    data class Decide(val item: String, val accept: Boolean) : PartyChange
    data class Move(val item: String, val to: Int) : PartyChange
    data class Pause(val paused: Boolean) : PartyChange
    /** [from] é a ocorrência atual vista por quem enviou. Um avanço reenviado não pula duas faixas. */
    data class Next(val from: String?) : PartyChange
    data class Kick(val person: String) : PartyChange
    data class SetDj(val person: String, val controls: Set<PartyControl>) : PartyChange
    data class SetBackup(val person: String?) : PartyChange
    data class SetOpen(val open: Boolean) : PartyChange
    data object TakeOver : PartyChange
    data object End : PartyChange
}

data class PartyCommand(val id: String, val by: String, val epoch: Long, val expires: Long, val change: PartyChange)

enum class PartyRefusal(val message: String) {
    ENDED("A festa terminou."), EXPIRED("O comando venceu antes de chegar."),
    OLD_HOST("A administração da festa mudou."), NOT_IN("Este participante não está na festa."),
    CLOSED("A entrada está fechada."), NO_CONTROL("Este participante não tem esse controle."),
    LIMIT("O limite de pedidos foi atingido."), REPEATED("Esta música tocou há pouco tempo ou já está na fila."),
    NO_ACCESS("Esta música não está liberada para a festa."), GONE("O pedido ou a votação já foi encerrado.")
}
data class PartyResult(val party: Party, val refusal: PartyRefusal? = null, val repeated: Boolean = false)

/**
 * Aplica um comando. [access] decide se a faixa pode tocar no destino, por exemplo com
 * `{ state.decide(AccessRequest(party.host, LISTEN, party.group, it.source, it.track), now).allowed }`.
 * É consultado no pedido e de novo antes de tocar.
 */
fun Party.apply(command: PartyCommand, now: Long, access: (PartyItem) -> Boolean): PartyResult {
    fun no(reason: PartyRefusal) = PartyResult(this, reason)
    if (command.id in applied) return PartyResult(this, repeated = true)
    if (!live(now)) return no(PartyRefusal.ENDED)
    if (now >= command.expires) return no(PartyRefusal.EXPIRED)
    val by = command.by
    val change = command.change
    val guest = change is PartyChange.Join || change is PartyChange.Request || change is PartyChange.Vote || change is PartyChange.VoteSkip
    // Votos e pedidos de convidados sobrevivem à troca de anfitrião; controles não.
    if (!guest && command.epoch != epoch) return no(PartyRefusal.OLD_HOST)
    if (change !is PartyChange.Join && by != host && by !in people) return no(PartyRefusal.NOT_IN)
    fun controls(control: PartyControl) = by == host || control in djs[by].orEmpty()

    fun Party.done() = PartyResult(copy(applied = applied + command.id))
    fun find(id: String, status: PartyItemStatus) = items.firstOrNull { it.id == id && it.status == status }
    fun Party.mark(id: String, status: PartyItemStatus) = copy(items = items.map { if (it.id == id) it.copy(status = status) else it })

    return when (change) {
        is PartyChange.Join -> when {
            change.person != by || by in removed -> no(PartyRefusal.NOT_IN)
            by in people -> PartyResult(this, repeated = true)
            !open -> no(PartyRefusal.CLOSED)
            else -> copy(people = people + by).done()
        }
        is PartyChange.Request -> {
            if (items.any { it.id == change.item }) return PartyResult(this, repeated = true)
            val chooses = by == host || PartyControl.APPROVE in djs[by].orEmpty()
            val waits = !chooses && (settings.approval || settings.mode == PartyMode.DJ)
            val item = PartyItem(change.item, by, change.source, change.track, now,
                if (waits) PartyItemStatus.WAITING else PartyItemStatus.QUEUED)
            val pending = items.filter { it.status == PartyItemStatus.WAITING || it.status == PartyItemStatus.QUEUED }
            when {
                !chooses && pending.count { it.by == by } >= settings.perPerson -> no(PartyRefusal.LIMIT)
                settings.repeatGap > 0 && items.any { it.track == item.track && it.status != PartyItemStatus.REJECTED &&
                    (it in pending || now - (started[it.id] ?: 0) < settings.repeatGap) } -> no(PartyRefusal.REPEATED)
                !access(item) -> no(PartyRefusal.NO_ACCESS)
                else -> copy(items = items + item).done()
            }
        }
        is PartyChange.Vote -> {
            val item = items.firstOrNull { it.id == change.item && (it.status == PartyItemStatus.QUEUED || it.status == PartyItemStatus.WAITING) }
                ?: return no(PartyRefusal.GONE)
            val old = votes[item.id].orEmpty()
            if (change.seq <= (old[by]?.seq ?: Long.MIN_VALUE)) return PartyResult(this, repeated = true)
            copy(votes = votes + (item.id to old + (by to PartyVote(change.seq, change.up)))).done()
        }
        is PartyChange.VoteSkip -> {
            if (settings.skipVotes <= 0 || current == null || current != change.item) return no(PartyRefusal.GONE)
            if (change.seq <= (skips[by]?.seq ?: Long.MIN_VALUE)) return PartyResult(this, repeated = true)
            val voted = copy(skips = skips + (by to PartyVote(change.seq, change.up)))
            (if (voted.skips.values.count { it.up } >= settings.skipVotes) voted.advance(now, access) else voted).done()
        }
        is PartyChange.Decide -> when {
            !controls(PartyControl.APPROVE) -> no(PartyRefusal.NO_CONTROL)
            else -> {
                val item = find(change.item, PartyItemStatus.WAITING) ?: return no(PartyRefusal.GONE)
                if (change.accept && !access(item)) no(PartyRefusal.NO_ACCESS)
                else mark(item.id, if (change.accept) PartyItemStatus.QUEUED else PartyItemStatus.REJECTED).done()
            }
        }
        is PartyChange.Move -> {
            if (!controls(PartyControl.REORDER)) return no(PartyRefusal.NO_CONTROL)
            val item = find(change.item, PartyItemStatus.QUEUED) ?: return no(PartyRefusal.GONE)
            val queue = items.filter { it.status == PartyItemStatus.QUEUED && it != item }.toMutableList()
            queue.add(change.to.coerceIn(0, queue.size), item)
            copy(items = items.filter { it.status != PartyItemStatus.QUEUED } + queue).done()
        }
        is PartyChange.Pause -> if (!controls(PartyControl.PAUSE)) no(PartyRefusal.NO_CONTROL) else copy(paused = change.paused).done()
        is PartyChange.Next -> when {
            !controls(PartyControl.SKIP) -> no(PartyRefusal.NO_CONTROL)
            change.from != current -> no(PartyRefusal.GONE)
            else -> advance(now, access).done()
        }
        is PartyChange.Kick -> when {
            !controls(PartyControl.KICK) || change.person == host || by != host && change.person in djs -> no(PartyRefusal.NO_CONTROL)
            else -> copy(people = people - change.person, removed = removed + change.person, djs = djs - change.person,
                backup = backup.takeIf { it != change.person },
                votes = votes.mapValues { it.value - change.person }, skips = skips - change.person,
                items = items.map { if (it.by == change.person && it.status == PartyItemStatus.WAITING) it.copy(status = PartyItemStatus.REJECTED) else it }).done()
        }
        is PartyChange.SetDj -> when {
            by != host -> no(PartyRefusal.NO_CONTROL)
            change.person !in people -> no(PartyRefusal.NOT_IN)
            else -> copy(djs = if (change.controls.isEmpty()) djs - change.person else djs + (change.person to change.controls)).done()
        }
        is PartyChange.SetBackup -> when {
            by != host -> no(PartyRefusal.NO_CONTROL)
            change.person != null && change.person !in people -> no(PartyRefusal.NOT_IN)
            else -> copy(backup = change.person).done()
        }
        is PartyChange.SetOpen -> if (by != host) no(PartyRefusal.NO_CONTROL) else copy(open = change.open).done()
        // O transporte confirma antes que o anfitrião saiu; a nova versão invalida os comandos dele.
        PartyChange.TakeOver -> if (by != backup) no(PartyRefusal.NO_CONTROL)
            else copy(host = by, backup = null, epoch = epoch + 1, people = people - by + host, djs = djs - by).done()
        PartyChange.End -> if (by != host) no(PartyRefusal.NO_CONTROL)
            else copy(ended = true, open = false, current = null, epoch = epoch + 1).done()
    }
}

/** Ordem prevista conforme a modalidade. Empates ficam com o pedido mais antigo. */
fun Party.upcoming(): List<PartyItem> {
    val queue = items.filter { it.status == PartyItemStatus.QUEUED }
    return when (settings.mode) {
        PartyMode.DEMOCRATIC -> queue.sortedWith(compareByDescending<PartyItem> { score(it.id) }.thenBy { it.at })
        PartyMode.JUKEBOX -> {
            // Alterna entre pessoas, contando o que cada uma já ouviu nesta festa.
            val turns = items.filter { it.status == PartyItemStatus.PLAYED }.groupingBy { it.by }.eachCount().toMutableMap()
            queue.map { item -> val turn = turns[item.by] ?: 0; turns[item.by] = turn + 1; turn to item }
                .sortedWith(compareBy({ it.first }, { it.second.at })).map { it.second }
        }
        else -> queue
    }
}

private fun Party.advance(now: Long, access: (PartyItem) -> Boolean): Party {
    // Uma faixa que perdeu o acesso sai da fila sem tocar.
    val lost = mutableSetOf<String>()
    val next = upcoming().firstOrNull { item -> access(item).also { if (!it) lost += item.id } }
    return copy(items = items.map {
        when (it.id) { in lost -> it.copy(status = PartyItemStatus.REJECTED); next?.id -> it.copy(status = PartyItemStatus.PLAYED); else -> it }
    }, current = next?.id, skips = emptyMap(), started = if (next == null) started else started + (next.id to now))
}
