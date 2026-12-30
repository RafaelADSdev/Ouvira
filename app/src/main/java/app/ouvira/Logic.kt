package app.ouvira

import java.text.Normalizer

fun String.folded(): String = Normalizer.normalize(lowercase(), Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "").trim()

enum class OfflineRule { SKIP, RECOVER, WAIT }
enum class DeleteRule { KEEP, ASK, REMOVE }
enum class Skin(val title: String, val light: Boolean = false) {
    DARK("Escuro"),
    LIGHT("Claro", light = true),
    AMOLED("Preto AMOLED"),
    SYSTEM("Seguir o sistema"),
    OCEAN("Oceano"),
    FOREST("Floresta"),
    WINE("Vinho"),
    SAND("Areia", light = true),
    LAVENDER("Lavanda", light = true),
    MINT("Menta", light = true)
}
enum class Section(val title: String) {
    SONGS("Músicas"), ALBUMS("Álbuns"), ARTISTS("Artistas"), FOLDERS("Pastas"),
    LISTS("Playlists"), LIKES("Favoritas"), RECENT("Recentes"), SAVED("Offline")
}
enum class Shortcut(val label:String) {
    HOME("Início"), LISTS("Playlists"), LIBRARY("Biblioteca"), OFFLINE("Offline"),
    FOLDERS("Pastas"), FAVORITES("Favoritas"), RECENT("Recentes"), SONGS("Músicas")
}

data class Lyric(val time: Long, val line: String)
private val stamp = Regex("""\[(\d+):(\d{2})(?:[.:](\d{1,3}))?]""")
fun parseLyrics(input: String): List<Lyric> {
    val offset = Regex("""\[offset:([+-]?\d+)]""").find(input)?.groupValues?.get(1)?.toLongOrNull() ?: 0
    return input.lineSequence().flatMap { line ->
        val words = line.replace(stamp, "").trim()
        stamp.findAll(line).mapNotNull { match ->
            val (min, sec, ms) = match.destructured
            val minutes = min.toIntOrNull() ?: return@mapNotNull null
            if(sec.toInt() >= 60 || words.isEmpty()) return@mapNotNull null
            Lyric((minutes * 60000L + sec.toLong()*1000 + ms.padEnd(3,'0').toLong() - offset).coerceAtLeast(0), words)
        }
    }.sortedBy { it.time }.toList()
}

fun millisText(ms: Long): String {
    val t = ms.coerceAtLeast(0)/1000
    val tail = (t%60).toString().padStart(2,'0')
    return if(t>=3600) "${t/3600}:${(t/60%60).toString().padStart(2,'0')}:$tail" else "${t/60}:$tail"
}

data class NetworkChoice(val next: Int?, val pending: List<Int>)
fun offlineChoice(order: List<Int>, rule: OfflineRule, available: (Int) -> Boolean): NetworkChoice {
    val visited = mutableSetOf<Int>()
    val missed = mutableListOf<Int>()
    for (i in order) {
        if (!visited.add(i)) break
        if (available(i)) return NetworkChoice(i, missed)
        if (rule == OfflineRule.WAIT) return NetworkChoice(null, listOf(i))
        if (rule == OfflineRule.RECOVER) missed.add(i)
    }
    return NetworkChoice(null, missed)
}

fun shouldDelete(rule: DeleteRule, confirmedTrash: Boolean, owned: Boolean) =
    rule == DeleteRule.REMOVE && confirmedTrash && owned

fun needsDownload(remote: Boolean, complete: Boolean, folder: Boolean, onPlay: Boolean, manual: Boolean) =
    remote && !complete && (folder || onPlay || manual)

fun safeName(name: String): String =
    name.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim(' ', '.').ifEmpty { "Música" }
