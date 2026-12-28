package app.ouvira

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Base64
import java.util.Locale

const val DJ_PREFS_NAME = "ouvira_dj"
const val LYRICS_OFFSET_STEP_MS = 250L
const val LYRICS_OFFSET_MIN_MS = -15_000L
const val LYRICS_OFFSET_MAX_MS = 15_000L

/**
 * Limita o ajuste de offset das letras ao intervalo seguro de ±15 segundos.
 * Segue a convenção LRC já usada por [parseLyrics]:
 * - valor positivo (+500 ms): adianta a letra (aparece antes);
 * - valor negativo (-500 ms): atrasa a letra (aparece depois).
 */
fun clampLyricOffset(offsetMs: Long): Long =
    offsetMs.coerceIn(LYRICS_OFFSET_MIN_MS, LYRICS_OFFSET_MAX_MS)

/**
 * Formata o offset em português (ex.: "0,00 s", "+0,50 s", "-1,25 s").
 */
fun formatLyricOffset(offsetMs: Long): String {
    val clamped = clampLyricOffset(offsetMs)
    if (clamped == 0L) return "0,00 s"
    val locale = Locale.forLanguageTag("pt-BR")
    val seconds = clamped / 1000.0
    return String.format(locale, "%+.2f s", seconds)
}

/**
 * Descreve o efeito do offset em linguagem simples para o usuário.
 */
fun describeLyricOffset(offsetMs: Long): String {
    val clamped = clampLyricOffset(offsetMs)
    return when {
        clamped > 0L -> "Letra adiantada em ${formatLyricOffset(clamped)}"
        clamped < 0L -> "Letra atrasada em ${formatLyricOffset(-clamped)}"
        else -> "Sincronização original do arquivo"
    }
}

/**
 * Aplica o offset persistido (em milissegundos) a uma lista já parseada por [parseLyrics].
 */
fun applyLyricOffset(lines: List<Lyric>, offsetMs: Long): List<Lyric> {
    val clamped = clampLyricOffset(offsetMs)
    if (clamped == 0L || lines.isEmpty()) return lines
    return lines
        .map { lyric -> lyric.copy(time = (lyric.time - clamped).coerceAtLeast(0L)) }
        .sortedBy { it.time }
}

/**
 * Retorna o índice da linha ativa para [positionMs], considerando [offsetMs]
 * de forma consistente com [applyLyricOffset].
 */
fun activeLyricIndex(lines: List<Lyric>, positionMs: Long, offsetMs: Long = 0L): Int {
    val clamped = clampLyricOffset(offsetMs)
    val safePosition = positionMs.coerceAtLeast(0L)
    return lines.indexOfLast { lyric ->
        (lyric.time - clamped).coerceAtLeast(0L) <= safePosition
    }
}

/**
 * Lê o perfil ativo em SharedPreferences('ouvira_profiles'), chave String 'active', padrão 'local'.
 */
fun activeProfileId(context: Context): String {
    val prefs = context.getSharedPreferences(PROFILES_PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getString(PROFILES_ACTIVE_KEY, DEFAULT_PROFILE_ID)
        .orEmpty()
        .ifBlank { DEFAULT_PROFILE_ID }
}

/**
 * Persistência local por perfil para preferências do DJ, memória do aleatório
 * e ajustes de offset das letras.
 */
class DjStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(DJ_PREFS_NAME, Context.MODE_PRIVATE)
    )

    fun getLyricOffset(songId: String, profileId: String = DEFAULT_PROFILE_ID): Long {
        if (songId.isBlank()) return 0L
        return clampLyricOffset(prefs.getLong(lyricKey(profileId, songId), 0L))
    }

    fun setLyricOffset(songId: String, offsetMs: Long, profileId: String = DEFAULT_PROFILE_ID): Long {
        if (songId.isBlank()) return 0L
        val clamped = clampLyricOffset(offsetMs)
        val key = lyricKey(profileId, songId)
        val editor = prefs.edit()
        if (clamped == 0L) editor.remove(key) else editor.putLong(key, clamped)
        editor.apply()
        return clamped
    }

    fun clearLyricOffset(songId: String, profileId: String = DEFAULT_PROFILE_ID) {
        if (songId.isBlank()) return
        prefs.edit().remove(lyricKey(profileId, songId)).apply()
    }

    /**
     * Retorna apenas os offsets não-zero salvos para [profileId], indexados pelo ID original da faixa.
     */
    fun lyricOffsets(profileId: String = DEFAULT_PROFILE_ID): Map<String, Long> {
        val prefix = lyricPrefix(profileId)
        val result = LinkedHashMap<String, Long>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(prefix)) continue
            val ms = (value as? Number)?.toLong() ?: continue
            val clamped = clampLyricOffset(ms)
            if (clamped == 0L) continue
            val songId = decodeSegment(key.removePrefix(prefix)) ?: continue
            result[songId] = clamped
        }
        return result
    }

    fun shuffleMemory(profileId: String = DEFAULT_PROFILE_ID): List<String> {
        val raw = prefs.getString(memoryKey(profileId), "").orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(',').mapNotNull(::decodeSegment).filter { it.isNotBlank() }
    }

    fun recordShuffleMemory(
        profileId: String = DEFAULT_PROFILE_ID,
        songIds: List<String>,
        maxSize: Int = DEFAULT_SHUFFLE_MEMORY_SIZE
    ): List<String> {
        val next = DjEngine.nextMemory(shuffleMemory(profileId), songIds, maxSize)
        prefs.edit()
            .putString(memoryKey(profileId), next.joinToString(",", transform = ::encodeSegment))
            .apply()
        return next
    }

    fun clearShuffleMemory(profileId: String = DEFAULT_PROFILE_ID) {
        prefs.edit().remove(memoryKey(profileId)).apply()
    }

    fun offlineOnly(profileId: String = DEFAULT_PROFILE_ID): Boolean =
        prefs.getBoolean(offlineKey(profileId), false)

    fun setOfflineOnly(profileId: String = DEFAULT_PROFILE_ID, enabled: Boolean) {
        prefs.edit().putBoolean(offlineKey(profileId), enabled).apply()
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun lyricPrefix(profileId: String): String = "l:${encodeSegment(cleanProfile(profileId))}:"
    private fun lyricKey(profileId: String, songId: String): String =
        lyricPrefix(profileId) + encodeSegment(songId)

    private fun memoryKey(profileId: String): String = "m:${encodeSegment(cleanProfile(profileId))}"
    private fun offlineKey(profileId: String): String = "o:${encodeSegment(cleanProfile(profileId))}"

    private fun cleanProfile(profileId: String): String = profileId.ifBlank { DEFAULT_PROFILE_ID }

    private fun encodeSegment(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeSegment(encoded: String): String? =
        runCatching { String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull()
}

// --- API pública de conveniência para uso direto em Sheets.kt ---

/**
 * Lê o offset de letra salvo (em ms) para [songId] no perfil ativo (ou em [profileId]).
 */
fun lyricOffset(
    context: Context,
    songId: String,
    profileId: String = activeProfileId(context)
): Long = DjStore(context).getLyricOffset(songId, profileId)

/**
 * Salva o offset de letra (em ms, limitado a ±15 s) para [songId] no perfil ativo.
 * Retorna o valor efetivamente salvo. Passar 0 remove o registro.
 */
fun saveLyricOffset(
    context: Context,
    songId: String,
    offsetMs: Long,
    profileId: String = activeProfileId(context)
): Long = DjStore(context).setLyricOffset(songId, offsetMs, profileId)

/**
 * Aplica às linhas já parseadas por [parseLyrics] o offset salvo para [songId] no perfil ativo.
 */
fun applyLyricOffset(
    context: Context,
    songId: String,
    lines: List<Lyric>,
    profileId: String = activeProfileId(context)
): List<Lyric> = applyLyricOffset(lines, lyricOffset(context, songId, profileId))

/**
 * Controles prontos para inserir em Sheets.kt dentro do painel de letras sincronizadas.
 * Atualiza o armazenamento local imediatamente e notifica [onChanged] com o novo offset em ms.
 */
@Composable
fun LyricOffsetControls(
    songId: String,
    modifier: Modifier = Modifier,
    profileId: String? = null,
    onChanged: (Long) -> Unit = {}
) {
    val context = LocalContext.current
    val store = remember(context) { DjStore(context) }
    val resolvedProfile = profileId ?: remember(context, songId) { activeProfileId(context) }
    var offsetMs by remember(songId, resolvedProfile) {
        mutableLongStateOf(store.getLyricOffset(songId, resolvedProfile))
    }

    DisposableEffect(store, songId, resolvedProfile) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            val latest = store.getLyricOffset(songId, resolvedProfile)
            if (latest != offsetMs) offsetMs = latest
        }
        store.registerListener(listener)
        onDispose { store.unregisterListener(listener) }
    }

    fun update(target: Long) {
        val saved = store.setLyricOffset(songId, target, resolvedProfile)
        offsetMs = saved
        onChanged(saved)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Label("Ajuste de sincronização", 13, ink, FontWeight.SemiBold)
                Label(describeLyricOffset(offsetMs), 12, muted, lines = 2)
            }
            TextButton(
                onClick = { update(0L) },
                enabled = offsetMs != 0L
            ) {
                Text("Zerar")
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { update(offsetMs - LYRICS_OFFSET_STEP_MS) },
                enabled = offsetMs > LYRICS_OFFSET_MIN_MS,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text("−0,25 s", maxLines = 1)
            }
            Label(
                text = formatLyricOffset(offsetMs),
                size = 15,
                color = if (offsetMs == 0L) muted else lilac,
                weight = FontWeight.ExtraBold,
                modifier = Modifier.width(88.dp),
                align = TextAlign.Center
            )
            OutlinedButton(
                onClick = { update(offsetMs + LYRICS_OFFSET_STEP_MS) },
                enabled = offsetMs < LYRICS_OFFSET_MAX_MS,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text("+0,25 s", maxLines = 1)
            }
        }
    }
}
