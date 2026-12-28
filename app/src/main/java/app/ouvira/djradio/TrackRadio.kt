package app.ouvira

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Rádio local a partir de uma faixa. Relaciona músicas somente por metadados (artista, créditos,
 * álbum e pasta) e, com consentimento, pelo histórico de escuta. Não analisa áudio.
 */
internal object TrackRadio {
    private const val DAY = 86_400_000L
    private const val MIN_LISTEN = 30_000L

    /**
     * @param useHistory quando falso, ignora [listening], `Song.count`, `Song.played` e
     *   [DjContext.recentIds]. Favoritas e [boostedIds] são escolhas explícitas e continuam valendo.
     * @param discovery de 0 (só faixas com relação identificada) a 100 (mais artistas diferentes e
     *   faixas sem relação nos metadados, sempre identificadas na explicação).
     * A semente pode estar em `excludedIds`, por exemplo quando a fila atual é excluída.
     */
    fun picks(
        songs: List<Song>, seed: Song, ctx: DjContext, listening: List<Listening>,
        boostedIds: Set<String>, useHistory: Boolean, discovery: Int
    ): List<DjPick> {
        val limit = ctx.maxItems
        if (limit <= 0) return emptyList()
        val level = discovery.coerceIn(0, 100)
        val adventure = level / 100.0

        val origin = Track(seed)
        val candidates = eligible(songs, origin, ctx, boostedIds)
        if (candidates.isEmpty()) return emptyList()
        val history = if (useHistory) History(listening, seed.id, ctx) else null
        val boostedArtists = (candidates + origin).filter { it.song.id in boostedIds }
            .mapNotNullTo(HashSet()) { it.lead }
        val folderSize = candidates.count { it.folder != null && it.folder == origin.folder } + 1
        // Uma pasta que reúne mais da metade da biblioteca não diz nada sobre a faixa.
        val folderWeight = if (folderSize * 2 <= candidates.size + 1)
            1.5 * (1.0 - folderSize.toDouble() / (candidates.size + 1)) else 0.0

        val near = ArrayList<Ranked>()
        val far = ArrayList<Ranked>()
        for (track in candidates) {
            val song = track.song
            val sameArtist = origin.artist != null && track.artist == origin.artist
            val shared = sameArtist || track.credits.any { it in origin.credits }
            val sameFolder = folderWeight > 0 && track.folder != null && track.folder == origin.folder
            // Títulos como "Ao vivo" se repetem: o álbum só conta com artista ou pasta em comum.
            val sameAlbum = origin.album != null && track.album == origin.album &&
                (shared || track.folder != null && track.folder == origin.folder)
            val together = history?.together(song.id) ?: 0.0
            val relation = (if (sameArtist) 3.5 else if (shared) 3.0 else 0.0) +
                (if (sameAlbum) { if (shared) 0.8 else 3.0 } else 0.0) +
                (if (together > 0) 1.5 + 2.0 * together else 0.0) +
                (if (sameFolder) folderWeight else 0.0)
            val otherArtist = track.lead != null && track.lead != origin.lead

            var score = relation * (1.0 - 0.5 * adventure)
            if (otherArtist) score += 1.5 * adventure
            val boosted = song.id in boostedIds
            val boostedArtist = !boosted && track.lead != null && track.lead in boostedArtists
            if (boosted) score += 2.0 else if (boostedArtist) score += 0.7
            if (song.favorite) score += 0.8
            if (history != null) score += history.adjust(song, adventure)
            score += Random(mix(ctx.randomSeed, ctx.profileId, song.id)).nextDouble() * 0.6

            val main = when {
                sameArtist && sameAlbum -> "Mesmo artista e álbum nos metadados"
                sameArtist -> "Mesmo artista nos metadados"
                shared && sameAlbum -> "Mesmo álbum e artista em comum nos créditos"
                shared -> "Artista em comum nos créditos"
                sameAlbum -> "Mesmo álbum nos metadados"
                together > 0 -> "Você já ouviu as duas nas mesmas horas do dia"
                sameFolder -> "Da mesma pasta da faixa inicial"
                otherArtist && origin.lead != null -> "Descoberta: outro artista, sem relação nos metadados"
                else -> "Descoberta: sem relação identificada nos metadados"
            }
            val detail = when {
                boosted -> "você pediu mais desta"
                song.favorite -> "favorita"
                boostedArtist -> "artista de uma faixa que você reforçou"
                history == null -> null
                !history.heard(song) -> "sem registro de escuta"
                history.usualHour(song.id) -> "você costuma ouvir perto deste horário"
                else -> null
            }
            val pick = DjPick(song, if (detail == null) main else "$main · $detail", score)
            (if (relation > 0) near else far) += Ranked(track, pick)
        }

        val related = Pool(near)
        val unrelated = Pool(far)
        val farLimit = (limit.toLong() * level + 99) / 100
        val used = HashMap<String, Int>()
        val penalty = 0.8 + 1.2 * adventure
        val result = ArrayList<DjPick>(minOf(limit, candidates.size))
        var last: String? = null
        var farUsed = 0L
        while (result.size < limit) {
            // Enquanto há relacionadas, as descobertas ocupam no máximo metade da rádio.
            val explore = farUsed < farLimit && !unrelated.empty &&
                (related.empty || (result.size + 1L) * level / 200 > farUsed)
            if (!explore && related.empty) break
            val open = limit - result.size
            val planned = (limit.toLong() * level / 200 - farUsed).coerceIn(0, unrelated.size.toLong()).toInt()
            val next = if (explore) unrelated.take(last, used, penalty, minOf(open.toLong(), farLimit - farUsed).toInt())
                else related.take(last, used, penalty, open - planned)
            if (explore) farUsed++
            last = next.track.lead
            last?.let { used[it] = (used[it] ?: 0) + 1 }
            result += next.pick
        }
        return result
    }

    private fun eligible(songs: List<Song>, origin: Track, ctx: DjContext, boosted: Set<String>): List<Track> {
        // Se o mesmo id vier em estados diferentes, o bloqueio prevalece.
        val blocked = songs.filter { it.hidden || it.trashed }.mapTo(HashSet()) { it.id }
        val copies = Copies()
        copies.add(origin)
        // Outra cópia de uma faixa restrita não pode ocupar o lugar dela.
        songs.asSequence().filter { it.id in ctx.excludedIds && it.id != origin.song.id }
            .distinctBy { it.id }.forEach { copies.add(Track(it)) }
        return songs.asSequence()
            .filter { it.id != origin.song.id && it.id !in blocked && it.id !in ctx.excludedIds }
            .filter { !ctx.offlineOnly || it.offline }
            .sortedWith(compareByDescending<Song> { it.offline }.thenByDescending { it.id in boosted }
                .thenByDescending { it.favorite }.thenBy { it.id })
            .distinctBy { it.id }.map { Track(it) }.filter { copies.add(it) }.toList()
    }

    private class Track(val song: Song) {
        val artist = song.artist.known(unknownArtists)
        val album = song.album.known(unknownAlbums)
        val folder = song.folder.known(emptySet())?.let { song.source to it }
        val title = song.title.known(emptySet())
        private val names = artist?.replace(brackets, " ")?.split(artistBreak).orEmpty()
            .mapNotNull { it.known(unknownArtists) }
        val lead = names.firstOrNull() ?: artist
        val credits: Set<String> = (names + title?.let { guests.find(it) }?.groupValues?.get(1)
            ?.split(guestBreak).orEmpty().mapNotNull { it.known(unknownArtists) }
            .filterNot { partNumber.matches(it) }).toSet()
    }

    /** Reconhece cópias por conteúdo idêntico ou por título, artista e duração compatíveis. */
    private class Copies {
        private val files = HashSet<Pair<Long, Long>>()
        private val tags = HashMap<Pair<String, String>, MutableList<Track>>()

        fun add(track: Track): Boolean {
            val song = track.song
            val file = if (song.checksum >= 0 && song.bytes > 0) song.checksum to song.bytes else null
            val tag = if (track.title != null && track.lead != null) track.lead to track.title else null
            val copy = file != null && file in files || tag != null && tags[tag].orEmpty().any { same(it, track) }
            // Uma cópia também entra no índice, pois pode ter dados que a primeira não tinha.
            file?.let(files::add)
            tag?.let { tags.getOrPut(it) { ArrayList() }.add(track) }
            return !copy
        }

        private fun same(a: Track, b: Track) = if (a.song.duration > 0 && b.song.duration > 0)
            abs(a.song.duration - b.song.duration) <= 2_000
        else a.album == null || b.album == null || a.album == b.album
    }

    /** Só é criada com consentimento. Nenhum outro ponto lê dados de escuta. */
    private class History(rows: List<Listening>, seedId: String, private val ctx: DjContext) {
        private val slots = HashMap<String, MutableSet<Pair<Long, Int>>>()
        private val seedSlots: Set<Pair<Long, Int>>
        private val recent = HashMap<String, Int>()

        init {
            for (row in rows) if (row.ms >= MIN_LISTEN && row.hour in 0..23)
                slots.getOrPut(row.song) { HashSet() }.add(row.day to row.hour)
            seedSlots = slots[seedId].orEmpty()
            ctx.recentIds.forEachIndexed { index, id -> recent.putIfAbsent(id, index) }
        }

        /** Uma única hora em comum pode ser acaso; são necessárias pelo menos duas. */
        fun together(id: String): Double {
            val own = slots[id] ?: return 0.0
            val common = own.count { it in seedSlots }
            return if (common < 2) 0.0 else common / sqrt(own.size.toDouble() * seedSlots.size)
        }

        fun heard(song: Song) = song.count > 0 || song.played > 0 || song.id in slots || song.id in recent

        fun usualHour(id: String): Boolean {
            val hour = Math.floorMod(ctx.hour, 24)
            return slots[id].orEmpty().filter { (_, h) -> abs(h - hour).let { minOf(it, 24 - it) } <= 1 }
                .distinctBy { it.first }.size >= 2
        }

        fun adjust(song: Song, adventure: Double): Double {
            var value = if (heard(song)) (1 - adventure) * minOf(1.5, ln(1.0 + song.count.coerceAtLeast(0)) * 0.5)
                else adventure * 1.5
            if (usualHour(song.id)) value += 0.5
            val rank = recent[song.id]
            if (rank != null) value -= 3.0 * (1.0 - rank / 30.0).coerceAtLeast(0.15)
            else if (song.played > 0 && ctx.nowMillis - song.played < DAY) value -= 1.5
            return value
        }
    }

    private class Ranked(val track: Track, val pick: DjPick)

    /** Uma fila por artista. Faixas sem artista conhecido não contam como sendo do mesmo artista. */
    private class Pool(items: List<Ranked>) {
        private val queues = items.groupBy { it.track.lead }.mapValues { (_, own) ->
            val albums = HashMap<String?, Int>()
            own.sortedWith(order).map { item ->
                val repeated = albums.merge(item.track.album, 1, Int::plus)!! - 1
                val drop = if (item.track.album == null) 0.0 else repeated * 0.4
                Ranked(item.track, item.pick.copy(score = item.pick.score - drop))
            }.sortedWith(order).let { ArrayDeque(it) }
        }.toMutableMap()
        var size = items.size
            private set
        val empty get() = size == 0

        /** [slots] é quantas vagas ainda devem sair desta fila. */
        fun take(last: String?, used: Map<String, Int>, penalty: Double, slots: Int): Ranked {
            val open = minOf(slots, size)
            // Um artista que ainda precisará de mais da metade das vagas entra já, para não se acumular no fim.
            val due = queues.entries.firstOrNull { (artist, own) ->
                artist != null && artist != last && open - (size - own.size) > open / 2
            }
            fun value(entry: Map.Entry<String?, ArrayDeque<Ranked>>) =
                entry.value.first().pick.score - (used[entry.key] ?: 0) * penalty
            val best = compareBy<Map.Entry<String?, ArrayDeque<Ranked>>> { last != null && it.key == last }
                .thenByDescending { value(it) }.thenBy { it.value.first().pick.song.id }
            val entry = due ?: queues.entries.minWith(best)
            val item = entry.value.removeAt(0)
            size--
            if (entry.value.isEmpty()) queues.remove(entry.key)
            return item
        }
    }

    private val order = compareByDescending<Ranked> { it.pick.score }.thenBy { it.pick.song.id }
    private val spaces = Regex("\\s+")
    private val brackets = Regex("[()\\[\\]]")
    private val artistBreak = Regex("\\s+(?:feat\\.?|ft\\.?|featuring|part\\.)\\s+|\\s*;\\s*|,\\s+|\\s+/\\s+")
    private val guests = Regex("[(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|part\\.)\\s+([^)\\]]+)")
    private val guestBreak = Regex("\\s*[,;&]\\s*|\\s+e\\s+")
    private val partNumber = Regex("[0-9]+|[ivx]+")
    private val unknownArtists = setOf("artista desconhecido", "desconhecido", "unknown artist", "unknown",
        "<unknown>", "google drive", "varios artistas", "various artists", "various")
    private val unknownAlbums = setOf("sem album", "album desconhecido", "unknown album", "unknown", "<unknown>")

    private fun String.known(missing: Set<String>): String? =
        folded().replace(spaces, " ").takeIf { it.isNotEmpty() && it !in missing }

    private fun mix(seed: Long, profile: String, id: String): Long =
        (seed * 31 + profile.hashCode()) * 1_000_003L + id.hashCode()
}
