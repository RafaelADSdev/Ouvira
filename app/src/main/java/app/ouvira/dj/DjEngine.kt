package app.ouvira

import kotlin.math.abs
import kotlin.random.Random

const val DEFAULT_PROFILE_ID = "local"
const val PROFILES_PREFS_NAME = "ouvira_profiles"
const val PROFILES_ACTIVE_KEY = "active"
const val DEFAULT_SHUFFLE_MEMORY_SIZE = 60

enum class DjMode(val label: String) {
    MOMENT("Mix do momento"),
    REDISCOVERY("Redescobertas"),
    RADIO("Rádio"),
    SHUFFLE("Aleatório")
}

enum class DayPhase(val label: String, val title: String, val hours: IntRange) {
    DAWN("Madrugada", "Mix da madrugada", 0..5),
    MORNING("Manhã", "Mix da manhã", 6..11),
    AFTERNOON("Tarde", "Mix da tarde", 12..17),
    NIGHT("Noite", "Mix da noite", 18..23)
}

fun dayPhase(hour: Int): DayPhase {
    val normalized = ((hour % 24) + 24) % 24
    return DayPhase.entries.first { normalized in it.hours }
}

sealed interface RadioSeed {
    val label: String

    data class Artist(val name: String) : RadioSeed {
        override val label: String get() = name
    }

    data class Album(val title: String, val artist: String = "") : RadioSeed {
        override val label: String
            get() = if (artist.isBlank()) title else "$title · $artist"
    }
}

data class DjPick(
    val song: Song,
    val reason: String,
    val score: Double = 0.0
)

data class DjSelection(
    val title: String,
    val subtitle: String,
    val picks: List<DjPick>,
    val mode: DjMode,
    val offlineOnly: Boolean,
    val phase: DayPhase,
    val seed: RadioSeed? = null,
    val memoryReset: Boolean = false
) {
    val songs: List<Song> get() = picks.map { it.song }
}

data class DjContext(
    val profileId: String = DEFAULT_PROFILE_ID,
    val nowMillis: Long,
    val hour: Int,
    val offlineOnly: Boolean = false,
    val recentIds: List<String> = emptyList(),
    val excludedIds: Set<String> = emptySet(),
    val maxItems: Int = 25,
    val useHistory: Boolean = true,
    val boostedIds: Set<String> = emptySet(),
    val randomSeed: Long = 0L
)

private const val DAY_MS = 86_400_000L

/**
 * Motor local de recomendações, rádio por artista/álbum e aleatório com memória.
 * Não executa chamadas de rede, não baixa faixas e respeita duplicatas, exclusões e modo offline.
 */
object DjEngine {
    private fun DjContext.boost(song: Song) = if (song.id in boostedIds) 3.0 else 0.0

    /**
     * Filtra faixas reproduzíveis mantendo uma única ocorrência por [Song.id],
     * descartando itens ocultos, na lixeira, bloqueados e (quando [offlineOnly]) somente nuvem.
     */
    fun filterPlayable(
        songs: List<Song>,
        offlineOnly: Boolean,
        excludedIds: Set<String> = emptySet()
    ): List<Song> {
        val seen = HashSet<String>(songs.size)
        val result = ArrayList<Song>(songs.size)
        for (song in songs) {
            if (song.hidden || song.trashed) continue
            if (song.id in excludedIds) continue
            if (offlineOnly && !song.offline) continue
            if (seen.add(song.id)) result.add(song)
        }
        return result
    }

    /**
     * Monta o mix do momento combinando a faixa horária atual com o histórico de escuta,
     * favoritas, memória recente e variedade de artistas.
     */
    fun momentMix(
        songs: List<Song>,
        listening: List<Listening>,
        ctx: DjContext
    ): DjSelection {
        val phase = dayPhase(ctx.hour)
        val playable = filterPlayable(songs, ctx.offlineOnly, ctx.excludedIds)
        val limit = ctx.maxItems.coerceAtLeast(0)
        if (playable.isEmpty() || limit == 0) {
            return DjSelection(
                title = phase.title,
                subtitle = emptySubtitle(ctx.offlineOnly),
                picks = emptyList(),
                mode = DjMode.MOMENT,
                offlineOnly = ctx.offlineOnly,
                phase = phase
            )
        }

        val currentHour = ((ctx.hour % 24) + 24) % 24
        val phaseMs = HashMap<String, Long>()
        val exactHourMs = HashMap<String, Long>()
        val nearHourMs = HashMap<String, Long>()
        val totalMs = HashMap<String, Long>()
        for (row in listening) {
            totalMs[row.song] = (totalMs[row.song] ?: 0L) + row.ms
            if (row.hour in phase.hours) {
                phaseMs[row.song] = (phaseMs[row.song] ?: 0L) + row.ms
            }
            val dist = hourDistance(row.hour, currentHour)
            if (dist == 0) {
                exactHourMs[row.song] = (exactHourMs[row.song] ?: 0L) + row.ms
            } else if (dist == 1) {
                nearHourMs[row.song] = (nearHourMs[row.song] ?: 0L) + row.ms
            }
        }

        val recentRank = recentPenaltyMap(ctx.recentIds)
        val hasPhaseHistory = playable.any { (phaseMs[it.id] ?: 0L) > 0L }
        val scored = playable.map { song ->
            val pMs = phaseMs[song.id] ?: 0L
            val eMs = exactHourMs[song.id] ?: 0L
            val nMs = nearHourMs[song.id] ?: 0L
            val tMs = totalMs[song.id] ?: 0L
            val idleDays = idleDays(song, ctx.nowMillis)
            val recentPenalty = recentRank[song.id] ?: 0.0

            val phaseBoost = when {
                eMs > 0L -> 5.0 + (eMs / 60_000.0).coerceAtMost(4.0)
                nMs > 0L -> 3.4 + (nMs / 60_000.0).coerceAtMost(3.5)
                pMs > 0L -> 2.4 + (pMs / 60_000.0).coerceAtMost(3.0)
                else -> 0.0
            }
            val tasteBoost =
                (if (song.favorite) 2.2 else 0.0) +
                    (song.count.coerceAtMost(20) * 0.14) +
                    ((tMs / 60_000.0).coerceAtMost(15.0) * 0.08) +
                    (if (idleDays in 3..60) 0.8 else 0.0) +
                    (if (song.offline) 0.35 else 0.0)
            val jitter = deterministicJitter(ctx.randomSeed, ctx.profileId, song.id, 0.45)
            val score = phaseBoost + tasteBoost + jitter - recentPenalty + ctx.boost(song)

            val reason = when {
                song.id in ctx.boostedIds -> "Você pediu mais desta faixa"
                eMs > 0L || nMs > 0L -> "Você costuma ouvir perto deste horário"
                pMs > 0L -> "Combina com sua ${phase.label.lowercase()}"
                song.favorite && ctx.offlineOnly -> "Favorita pronta para ouvir offline"
                song.favorite -> "Favorita para este momento"
                idleDays >= 14 -> "Boa pedida fora da sua rotação há $idleDays dias"
                ctx.offlineOnly && song.count > 0 -> "Offline e já ouvida ${playCountLabel(song.count)}"
                ctx.offlineOnly -> "Offline e pronta para tocar"
                song.count > 0 -> "Entre as suas ouvidas (${playCountLabel(song.count)})"
                else -> "Sugestão para variar sua ${phase.label.lowercase()}"
            }
            DjPick(song, reason, score)
        }

        val chosen = diversifyArtists(
            ranked = scored.sortedWith(compareByDescending<DjPick> { it.score }.thenBy { it.song.id }),
            limit = limit,
            maxConsecutiveSameArtist = 1
        )
        val subtitle = buildString {
            append(if (hasPhaseHistory) "Baseado no seu histórico da ${phase.label.lowercase()}" else "Seleção local para a ${phase.label.lowercase()}")
            if (ctx.offlineOnly) append(" · só offline")
        }
        return DjSelection(
            title = phase.title,
            subtitle = subtitle,
            picks = chosen,
            mode = DjMode.MOMENT,
            offlineOnly = ctx.offlineOnly,
            phase = phase
        )
    }

    /**
     * Seleciona faixas para redescoberta: músicas ouvidas antes mas paradas há pelo menos
     * [minIdleDays] dias, ou adicionadas há mais tempo com poucas reproduções.
     */
    fun rediscoveries(
        songs: List<Song>,
        ctx: DjContext,
        minIdleDays: Int = 7
    ): DjSelection {
        val phase = dayPhase(ctx.hour)
        val playable = filterPlayable(songs, ctx.offlineOnly, ctx.excludedIds)
        val limit = ctx.maxItems.coerceAtLeast(0)
        if (playable.isEmpty() || limit == 0) {
            return DjSelection(
                title = "Redescobertas",
                subtitle = emptySubtitle(ctx.offlineOnly),
                picks = emptyList(),
                mode = DjMode.REDISCOVERY,
                offlineOnly = ctx.offlineOnly,
                phase = phase
            )
        }

        val recentRank = recentPenaltyMap(ctx.recentIds)
        val idleCutoff = minIdleDays.coerceAtLeast(1)
        val candidates = playable.map { song ->
            val daysSincePlay = idleDays(song, ctx.nowMillis)
            val daysSinceAdded = ((ctx.nowMillis - song.added).coerceAtLeast(0L) / DAY_MS).toInt()
            val playedBefore = song.played > 0L || song.count > 0
            val recentPenalty = recentRank[song.id] ?: 0.0
            val jitter = deterministicJitter(ctx.randomSeed, ctx.profileId, song.id, 0.35)

            val tierScore = when {
                playedBefore && daysSincePlay >= idleCutoff ->
                    6.0 + (daysSincePlay.coerceAtMost(120) * 0.05) +
                        (if (song.favorite) 2.2 else 0.0) +
                        (song.count.coerceAtMost(25) * 0.12)
                !playedBefore && daysSinceAdded >= idleCutoff ->
                    4.0 + (daysSinceAdded.coerceAtMost(180) * 0.03) +
                        (if (song.favorite) 1.5 else 0.0)
                !playedBefore ->
                    2.6 + (if (song.favorite) 1.4 else 0.0)
                else ->
                    1.0 + (daysSincePlay * 0.08) + (if (song.favorite) 1.0 else 0.0)
            }
            val score = tierScore + jitter - recentPenalty + ctx.boost(song)

            val reason = when {
                !ctx.useHistory -> "Escolha da biblioteca, sem usar histórico"
                playedBefore && daysSincePlay >= idleCutoff && song.favorite ->
                    "Favorita que não toca há ${daysLabel(daysSincePlay)}"
                playedBefore && daysSincePlay >= idleCutoff ->
                    "Você não ouve há ${daysLabel(daysSincePlay)}"
                !playedBefore && daysSinceAdded >= idleCutoff ->
                    "Na biblioteca há ${daysLabel(daysSinceAdded)} e ainda não tocou"
                !playedBefore ->
                    "Ainda não foi ouvida neste aparelho"
                daysSincePlay > 0 ->
                    "Não toca há ${daysLabel(daysSincePlay)}"
                else ->
                    "Ouvida recentemente, sem outras antigas disponíveis"
            }
            DjPick(song, reason, score)
        }

        val chosen = diversifyArtists(
            ranked = candidates.sortedWith(compareByDescending<DjPick> { it.score }.thenBy { it.song.id }),
            limit = limit,
            maxConsecutiveSameArtist = 1
        )
        val idleCount = playable.count { (it.played > 0L || it.count > 0) && idleDays(it, ctx.nowMillis) >= idleCutoff }
        val subtitle = buildString {
            append(
                if (!ctx.useHistory) "Variedade da biblioteca sem usar o histórico"
                else if (idleCount > 0) "Faixas que sumiram da sua rotina há $idleCutoff+ dias"
                else "Joias pouco tocadas da sua biblioteca"
            )
            if (ctx.offlineOnly) append(" · só offline")
        }
        return DjSelection(
            title = "Redescobertas",
            subtitle = subtitle,
            picks = chosen,
            mode = DjMode.REDISCOVERY,
            offlineOnly = ctx.offlineOnly,
            phase = phase
        )
    }

    /**
     * Lista sementes disponíveis para rádio por artista ou álbum, priorizando as mais completas.
     */
    fun radioSeeds(
        songs: List<Song>,
        offlineOnly: Boolean = false,
        excludedIds: Set<String> = emptySet()
    ): List<RadioSeed> {
        val playable = filterPlayable(songs, offlineOnly, excludedIds)
        val artists = playable
            .filter { it.artist.isNotBlank() }
            .groupBy { it.artist }
            .entries
            .sortedWith(
                compareByDescending<Map.Entry<String, List<Song>>> { entry -> entry.value.size }
                    .thenByDescending { entry -> entry.value.count { it.favorite } }
                    .thenBy { entry -> entry.key.folded() }
            )
            .map { RadioSeed.Artist(it.key) }

        val albums = playable
            .filter { it.album.isNotBlank() }
            .groupBy { it.album to it.artist }
            .entries
            .sortedWith(
                compareByDescending<Map.Entry<Pair<String, String>, List<Song>>> { entry -> entry.value.size }
                    .thenByDescending { entry -> entry.value.count { it.favorite } }
                    .thenBy { entry -> entry.key.first.folded() }
            )
            .map { RadioSeed.Album(it.key.first, it.key.second) }

        return artists + albums
    }

    /**
     * Gera uma rádio local a partir de um artista ou álbum: abre com as faixas da semente
     * e continua com faixas relacionadas pela biblioteca (mesmo artista, mesmo álbum ou afinidade local).
     */
    fun radio(
        songs: List<Song>,
        seed: RadioSeed,
        ctx: DjContext
    ): DjSelection {
        val phase = dayPhase(ctx.hour)
        val playable = filterPlayable(songs, ctx.offlineOnly, ctx.excludedIds)
        val limit = ctx.maxItems.coerceAtLeast(0)
        val title = when (seed) {
            is RadioSeed.Artist -> "Rádio de ${seed.name}"
            is RadioSeed.Album -> "Rádio · ${seed.title}"
        }
        if (playable.isEmpty() || limit == 0) {
            return DjSelection(
                title = title,
                subtitle = emptySubtitle(ctx.offlineOnly),
                picks = emptyList(),
                mode = DjMode.RADIO,
                offlineOnly = ctx.offlineOnly,
                phase = phase,
                seed = seed
            )
        }

        val recentRank = recentPenaltyMap(ctx.recentIds)
        val seedSongs = playable.filter { matchesSeed(it, seed) }
        val seedFolders = seedSongs.map { it.folder }.filter { it.isNotBlank() }.toSet()
        val seedArtists = seedSongs.map { it.artist }.filter { it.isNotBlank() }.toSet()
        val avgDuration = seedSongs.map { it.duration }.filter { it > 0L }.average().takeIf { !it.isNaN() }

        val seedPicks = seedSongs.map { song ->
            val score = 10.0 + ctx.boost(song) +
                (if (song.favorite) 1.5 else 0.0) +
                (song.count.coerceAtMost(20) * 0.1) +
                deterministicJitter(ctx.randomSeed, ctx.profileId, song.id, 0.5) -
                (recentRank[song.id] ?: 0.0) * 0.5
            val reason = when (seed) {
                is RadioSeed.Artist -> "Do artista ${seed.name}"
                is RadioSeed.Album -> "Do álbum ${seed.title}"
            }
            DjPick(song, reason, score)
        }.sortedWith(compareByDescending<DjPick> { it.score }.thenBy { it.song.id })

        val relatedPicks = playable.filterNot { matchesSeed(it, seed) }.map { song ->
            val sameArtist = seed is RadioSeed.Album && song.artist in seedArtists
            val sameFolder = song.folder.isNotBlank() && song.folder in seedFolders
            val similarDuration = avgDuration != null && song.duration > 0L && abs(song.duration - avgDuration) <= 45_000L
            val affinity = ctx.boost(song) +
                (if (sameArtist) 4.2 else 0.0) +
                    (if (sameFolder) 2.3 else 0.0) +
                    (if (similarDuration) 1.2 else 0.0) +
                    (if (song.favorite) 1.4 else 0.0) +
                    (song.count.coerceAtMost(15) * 0.09) +
                    (if (song.offline) 0.25 else 0.0) +
                    deterministicJitter(ctx.randomSeed, ctx.profileId, song.id, 0.6) -
                    (recentRank[song.id] ?: 0.0)

            val reason = when {
                sameArtist -> "Mesmo artista de ${seed.label}"
                sameFolder -> "Mesma pasta da faixa escolhida"
                similarDuration && song.favorite -> "Duração próxima e favorita"
                song.favorite -> "Favorita para complementar a rádio"
                similarDuration -> "Duração próxima"
                else -> "Variedade para estender a rádio"
            }
            DjPick(song, reason, affinity)
        }.sortedWith(compareByDescending<DjPick> { it.score }.thenBy { it.song.id })

        val orderedSeeds = if (seed is RadioSeed.Album) {
            seedPicks
        } else {
            // Variar álbuns dentro do mesmo artista quando possível.
            diversifyByKey(seedPicks, limit) { it.song.album }
        }
        val remaining = (limit - orderedSeeds.size).coerceAtLeast(0)
        val orderedRelated = diversifyArtists(relatedPicks, remaining, maxConsecutiveSameArtist = 1)
        val allPicks = (orderedSeeds + orderedRelated).take(limit)

        val subtitle = buildString {
            append("${seedSongs.size} da semente")
            if (orderedRelated.isNotEmpty()) append(" + ${orderedRelated.size} relacionadas")
            if (ctx.offlineOnly) append(" · só offline")
        }
        return DjSelection(
            title = title,
            subtitle = subtitle,
            picks = allPicks,
            mode = DjMode.RADIO,
            offlineOnly = ctx.offlineOnly,
            phase = phase,
            seed = seed
        )
    }

    /**
     * Aleatório inteligente com memória: evita repetir faixas tocadas recentemente até esgotar o catálogo
     * e evita agrupar o mesmo artista em sequência sempre que houver alternativa.
     */
    fun smartShuffle(
        songs: List<Song>,
        ctx: DjContext
    ): DjSelection {
        val phase = dayPhase(ctx.hour)
        val playable = filterPlayable(songs, ctx.offlineOnly, ctx.excludedIds)
        val limit = ctx.maxItems.coerceAtLeast(0)
        if (playable.isEmpty() || limit == 0) {
            return DjSelection(
                title = "Aleatório inteligente",
                subtitle = emptySubtitle(ctx.offlineOnly),
                picks = emptyList(),
                mode = DjMode.SHUFFLE,
                offlineOnly = ctx.offlineOnly,
                phase = phase
            )
        }

        val recentSet = ctx.recentIds.toSet()
        val recentIndex = HashMap<String, Int>(ctx.recentIds.size)
        ctx.recentIds.forEachIndexed { idx, id -> recentIndex.putIfAbsent(id, idx) }

        val fresh = playable.filter { it.id !in recentSet }
        val memoryReset = fresh.isEmpty()
        val rng = Random(ctx.randomSeed xor ctx.profileId.hashCode().toLong())

        val orderedPool: List<DjPick> = if (!memoryReset) {
            val shuffledFresh = fresh.shuffled(rng).map { song ->
                val reason = if (ctx.recentIds.isNotEmpty()) {
                    "Fora das últimas ${minOf(ctx.recentIds.size, playable.size)} ouvidas"
                } else if (ctx.offlineOnly) {
                    "Offline · pronta para tocar"
                } else {
                    if (ctx.useHistory) "Nova rodada com memória ativa" else "Ordem aleatória sem histórico"
                }
                DjPick(song, reason, 2.0)
            }
            val oldestFirst = playable
                .filter { it.id in recentSet }
                .sortedByDescending { recentIndex[it.id] ?: -1 }
                .map { song ->
                    DjPick(song, "Retorna mais tarde (já passou na memória)", 0.5)
                }
            shuffledFresh + oldestFirst
        } else {
            // Todas já passaram pela memória: priorizar as mais antigas na fila com leve embaralhamento.
            playable
                .sortedByDescending { recentIndex[it.id] ?: -1 }
                .chunked(3)
                .flatMap { chunk -> chunk.shuffled(rng) }
                .map { song ->
                    DjPick(song, "Memória reiniciada · mais antiga da fila", 1.0)
                }
        }

        val chosen = diversifyArtists(orderedPool, limit, maxConsecutiveSameArtist = 1)
        val subtitle = buildString {
            when {
                memoryReset -> append("Ciclo concluído — recomeçando pelas mais antigas")
                ctx.recentIds.isEmpty() -> append("Evita repetir artistas em sequência")
                else -> append("${fresh.size} inéditas na memória atual")
            }
            if (ctx.offlineOnly) append(" · só offline")
        }
        return DjSelection(
            title = "Aleatório inteligente",
            subtitle = subtitle,
            picks = chosen,
            mode = DjMode.SHUFFLE,
            offlineOnly = ctx.offlineOnly,
            phase = phase,
            memoryReset = memoryReset
        )
    }

    /**
     * Atualiza a memória circular de IDs tocados/sugeridos mantendo os mais recentes no início.
     */
    fun nextMemory(
        previous: List<String>,
        played: List<String>,
        maxSize: Int = DEFAULT_SHUFFLE_MEMORY_SIZE
    ): List<String> {
        if (maxSize <= 0) return emptyList()
        val combined = LinkedHashSet<String>()
        for (id in played) if (id.isNotBlank()) combined.add(id)
        for (id in previous) if (id.isNotBlank()) combined.add(id)
        return combined.take(maxSize)
    }

    private fun matchesSeed(song: Song, seed: RadioSeed): Boolean = when (seed) {
        is RadioSeed.Artist -> song.artist.equals(seed.name, ignoreCase = true)
        is RadioSeed.Album -> song.album.equals(seed.title, ignoreCase = true) &&
            (seed.artist.isBlank() || song.artist.equals(seed.artist, ignoreCase = true))
    }

    private fun diversifyArtists(
        ranked: List<DjPick>,
        limit: Int,
        maxConsecutiveSameArtist: Int
    ): List<DjPick> = diversifyByKey(ranked, limit, maxConsecutiveSameArtist) {
        it.song.artist.folded()
    }

    private fun diversifyByKey(
        ranked: List<DjPick>,
        limit: Int,
        maxConsecutive: Int = 1,
        keyOf: (DjPick) -> String
    ): List<DjPick> {
        if (ranked.isEmpty() || limit <= 0) return emptyList()
        val remaining = ranked.toMutableList()
        val result = ArrayList<DjPick>(minOf(limit, ranked.size))
        var lastKey = ""
        var run = 0

        while (remaining.isNotEmpty() && result.size < limit) {
            val pickIndex = if (lastKey.isNotEmpty() && run >= maxConsecutive) {
                remaining.indexOfFirst { keyOf(it) != lastKey }.takeIf { it >= 0 } ?: 0
            } else {
                0
            }
            val pick = remaining.removeAt(pickIndex)
            val key = keyOf(pick)
            if (key.isNotEmpty() && key == lastKey) {
                run++
            } else {
                lastKey = key
                run = 1
            }
            result.add(pick)
        }
        return result
    }

    private fun recentPenaltyMap(recentIds: List<String>): Map<String, Double> {
        val map = HashMap<String, Double>(recentIds.size)
        recentIds.forEachIndexed { index, id ->
            val decay = (1.0 - index / 30.0).coerceAtLeast(0.15)
            map.putIfAbsent(id, 3.2 * decay)
        }
        return map
    }

    private fun idleDays(song: Song, nowMillis: Long): Int {
        if (song.played <= 0L) return 0
        return ((nowMillis - song.played).coerceAtLeast(0L) / DAY_MS).toInt()
    }

    private fun hourDistance(a: Int, b: Int): Int {
        val diff = abs((((a % 24) + 24) % 24) - (((b % 24) + 24) % 24))
        return minOf(diff, 24 - diff)
    }

    private fun deterministicJitter(seed: Long, profileId: String, songId: String, scale: Double): Double {
        if (seed == 0L) return 0.0
        val hash = (seed * 31L) xor (profileId.hashCode().toLong() shl 16) xor songId.hashCode().toLong()
        val unit = Random(hash).nextDouble()
        return unit * scale
    }

    private fun daysLabel(days: Int): String = if (days == 1) "1 dia" else "$days dias"

    private fun playCountLabel(count: Int): String = if (count == 1) "1 vez" else "$count vezes"

    private fun emptySubtitle(offlineOnly: Boolean): String =
        if (offlineOnly) "Nenhuma música offline disponível" else "Adicione músicas à biblioteca para começar"
}
