package app.ouvira

import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * [offsetMs] é a posição do início da amostra na referência (zero se a amostra começou antes dela).
 * [score] vai de 0 a 100: concordância entre as assinaturas, não probabilidade de acerto.
 */
internal data class AcousticMatch(val id: String, val offsetMs: Long, val score: Int)

/**
 * Reconhecimento local de um trecho em gravações já indexadas. PCM mono, 11025 Hz, de -1 a +1.
 *
 * Cada quadro vira 32 bits: o sinal da variação, no tempo, da diferença de energia (log) entre
 * bandas vizinhas. Ganho e equalização fixa se cancelam nessa conta. A busca compara a amostra com
 * todas as posições da referência pela taxa de bits divergentes; o acaso fica perto de 50%.
 *
 * Sem estado mutável compartilhado. As duas funções são bloqueantes: chamar fora da main.
 * Formato: "OVA" + versão (4 bytes), número de quadros (4), CRC32 dos quadros (4), quadros (4 cada).
 */
internal object AcousticMatcher {
    private const val RATE = 11025
    private const val WINDOW = 4096
    private const val HOP = 512
    /** A amostra é analisada em passos menores para compensar o desalinhamento com a referência. */
    private const val PHASES = 4
    private const val LAG = 2
    private const val BITS = 32
    private const val BANDS = BITS + 1
    private const val LOW_HZ = 300.0
    private const val HIGH_HZ = 3400.0

    private const val MIN_PCM = 5 * RATE
    private const val MAX_REFERENCE = 120 * RATE
    private const val MAX_SAMPLE = 10 * RATE
    private const val MAX_FRAMES = (MAX_REFERENCE - WINDOW) / HOP + 1 - LAG
    private const val MIN_ACTIVE = 80

    /** Quadro silencioso no binário; uma assinatura real igual a zero é gravada como 1. */
    private const val SILENT = 0
    /** Energia média de -80 dBFS nas bandas úteis. */
    private const val SILENCE_POWER = 1e-8
    /** Piso, em energias médias do quadro: impede que bandas quase vazias decidam bits pelo ruído. */
    private const val FLOOR = 3f
    /** Bits usados por quadro da amostra: os de variação mais nítida, acima de [MIN_CHANGE]. */
    private const val STRONG_BITS = 16
    private const val MIN_CHANGE = 0.05f
    private const val MIN_EVIDENCE = MIN_ACTIVE * STRONG_BITS * 3 / 4

    private const val MAX_ERROR = 0.30
    private const val AMBIGUITY = 0.06
    /** Blocos de 3 s com todos os 32 bits, inclusive os fracos; por isso o corte é maior. */
    private const val COPY_BLOCK = 64
    private const val COPY_ERROR = 0.38
    private const val COPY_EQUAL = 0.8
    private const val COPY_COVERAGE = 0.6

    private const val HEADER = 12
    private const val MAGIC = 0x4F564101 // "OVA", versão 1

    private val window = FloatArray(WINDOW) { (0.5 - 0.5 * cos(2 * PI * it / WINDOW)).toFloat() }
    private val cosines = FloatArray(WINDOW / 2) { cos(2 * PI * it / WINDOW).toFloat() }
    private val sines = FloatArray(WINDOW / 2) { -sin(2 * PI * it / WINDOW).toFloat() }
    private val reversed = IntArray(WINDOW) {
        Integer.reverse(it) ushr (Integer.numberOfLeadingZeros(WINDOW) + 1)
    }
    private val edges = IntArray(BANDS + 1) {
        (LOW_HZ * (HIGH_HZ / LOW_HZ).pow(it.toDouble() / BANDS) * WINDOW / RATE).roundToInt()
    }

    private class Signature(val words: IntArray, val masks: IntArray)
    private class Candidate(val id: String, val words: IntArray, val start: Int, val error: Double)

    /** Impressão dos primeiros 120 s, ou vazio se houver menos de 5 s, silêncio ou som sem variação. */
    fun fingerprint(pcm: FloatArray): ByteArray {
        val signature = signature(pcm, min(pcm.size, MAX_REFERENCE), HOP) ?: return ByteArray(0)
        if (signature.masks.sumOf(Integer::bitCount) < MIN_EVIDENCE) return ByteArray(0)
        val words = signature.words
        val out = ByteBuffer.allocate(HEADER + words.size * 4)
        out.putInt(MAGIC).putInt(words.size).putInt(0)
        for (word in words) out.putInt(word)
        val bytes = out.array()
        out.putInt(8, checksum(bytes))
        return bytes
    }

    /**
     * Referências confiáveis, da melhor para a pior. Binários inválidos são ignorados.
     *
     * Devolve vazio também quando gravações diferentes explicam a amostra quase igualmente, como
     * duas faixas com a mesma introdução. Cópias da mesma gravação não são ambíguas: voltam todas.
     */
    fun identify(sample: FloatArray, references: Map<String, ByteArray>): List<AcousticMatch> {
        if (references.isEmpty()) return emptyList()
        val step = HOP / PHASES
        val fine = signature(sample, min(sample.size, MAX_SAMPLE), step) ?: return emptyList()
        val phases = Array(PHASES) { phase ->
            val size = (fine.words.size - phase + PHASES - 1) / PHASES
            Signature(
                IntArray(size) { fine.words[it * PHASES + phase] },
                IntArray(size) { fine.masks[it * PHASES + phase] },
            )
        }
        if (phases[0].masks.sumOf(Integer::bitCount) < MIN_EVIDENCE) return emptyList()

        val found = references.mapNotNull { (id, bytes) -> parse(bytes)?.let { search(id, phases, it) } }
            .sortedWith(compareBy<Candidate> { it.error }.thenBy { it.id })
        val best = found.firstOrNull() ?: return emptyList()
        val ambiguous = found.drop(1).any { it.error - best.error < AMBIGUITY && !sameRecording(best, it) }
        if (ambiguous) return emptyList()
        return found.map {
            AcousticMatch(it.id, max(0L, it.start * 1000L / RATE), (100 * (1 - 2 * it.error)).roundToInt())
        }
    }

    private fun search(id: String, phases: Array<Signature>, words: IntArray): Candidate? {
        var bestError = 1.0
        var bestStart = 0
        for (phase in 0 until PHASES) {
            val sample = phases[phase].words
            val masks = phases[phase].masks
            // A amostra pode começar antes da referência ou passar do fim dela.
            for (position in MIN_ACTIVE - sample.size..words.size - MIN_ACTIVE) {
                var different = 0
                var compared = 0
                for (i in max(0, -position) until min(sample.size, words.size - position)) {
                    val word = words[position + i]
                    if (word == SILENT) continue
                    different += Integer.bitCount((word xor sample[i]) and masks[i])
                    compared += Integer.bitCount(masks[i])
                }
                if (compared < MIN_EVIDENCE) continue
                val error = different.toDouble() / compared
                if (error < bestError) {
                    bestError = error
                    bestStart = position * HOP - phase * (HOP / PHASES)
                }
            }
        }
        return if (bestError <= MAX_ERROR) Candidate(id, words, bestStart, bestError) else null
    }

    /**
     * Verdadeiro se as referências coincidem quase por inteiro, e não só no trecho ouvido.
     * A conta é por bloco: a média geral confundiria uma cópia ruidosa com um trecho em comum.
     */
    private fun sameRecording(a: Candidate, b: Candidate): Boolean {
        val shift = ((b.start - a.start).toDouble() / HOP).roundToInt()
        val end = min(a.words.size, b.words.size - shift)
        var blocks = 0
        var equal = 0
        for (start in max(0, -shift)..end - COPY_BLOCK step COPY_BLOCK) {
            var different = 0
            var compared = 0
            for (i in start until start + COPY_BLOCK) {
                if (a.words[i] == SILENT || b.words[i + shift] == SILENT) continue
                different += Integer.bitCount(a.words[i] xor b.words[i + shift])
                compared += BITS
            }
            if (compared < COPY_BLOCK * BITS / 2) continue
            blocks++
            if (different <= compared * COPY_ERROR) equal++
        }
        val shorter = min(a.words.size, b.words.size) / COPY_BLOCK
        return blocks >= shorter * COPY_COVERAGE && equal >= blocks * COPY_EQUAL
    }

    private fun parse(bytes: ByteArray): IntArray? {
        if (bytes.size < HEADER + MIN_ACTIVE * 4) return null
        val input = ByteBuffer.wrap(bytes)
        if (input.getInt() != MAGIC) return null
        val frames = input.getInt()
        if (frames !in MIN_ACTIVE..MAX_FRAMES || bytes.size != HEADER + frames * 4) return null
        if (input.getInt() != checksum(bytes)) return null
        return IntArray(frames) { input.getInt() }
    }

    private fun checksum(bytes: ByteArray): Int =
        CRC32().apply { update(bytes, HEADER, bytes.size - HEADER) }.value.toInt()

    private fun signature(pcm: FloatArray, length: Int, step: Int): Signature? {
        if (length < MIN_PCM) return null
        val lag = LAG * HOP / step
        val rows = (length - WINDOW) / step + 1
        val energies = arrayOfNulls<FloatArray>(rows)
        val re = FloatArray(WINDOW)
        val im = FloatArray(WINDOW)
        for (row in 0 until rows) energies[row] = bands(pcm, row * step, re, im)

        val words = IntArray(rows - lag)
        val masks = IntArray(rows - lag)
        val change = FloatArray(BITS)
        for (row in words.indices) {
            val before = energies[row] ?: continue
            val after = energies[row + lag] ?: continue
            var word = 0
            for (bit in 0 until BITS) {
                change[bit] = (after[bit] - after[bit + 1]) - (before[bit] - before[bit + 1])
                if (change[bit] > 0) word = word or (1 shl bit)
            }
            words[row] = if (word == SILENT) 1 else word
            masks[row] = strongest(change)
        }
        return Signature(words, masks)
    }

    private fun strongest(change: FloatArray): Int {
        val sorted = FloatArray(BITS) { abs(change[it]) }.apply { sort() }
        val limit = max(MIN_CHANGE, sorted[BITS - STRONG_BITS])
        var mask = 0
        for (bit in 0 until BITS) if (abs(change[bit]) >= limit) mask = mask or (1 shl bit)
        return mask
    }

    /** Log da energia por banda, ou null se o quadro for silencioso. */
    private fun bands(pcm: FloatArray, start: Int, re: FloatArray, im: FloatArray): FloatArray? {
        for (i in 0 until WINDOW) {
            val value = pcm[start + i]
            re[reversed[i]] = if (value.isFinite()) value.coerceIn(-1f, 1f) * window[i] else 0f
        }
        im.fill(0f)
        transform(re, im)
        val out = FloatArray(BANDS)
        var total = 0.0
        for (band in 0 until BANDS) {
            var sum = 0f
            for (bin in edges[band] until edges[band + 1]) sum += re[bin] * re[bin] + im[bin] * im[bin]
            out[band] = sum / (edges[band + 1] - edges[band])
            total += sum
        }
        // Parseval com janela de Hann (energia média 3/8) e metade do espectro.
        if (total * 2 / (WINDOW.toDouble() * WINDOW * 0.375) < SILENCE_POWER) return null
        val floor = (total / (edges[BANDS] - edges[0])).toFloat() * FLOOR
        for (band in 0 until BANDS) out[band] = ln(out[band] + floor)
        return out
    }

    /** FFT radix-2 no lugar; a entrada já vem em ordem de bits invertida. */
    private fun transform(re: FloatArray, im: FloatArray) {
        var half = 1
        while (half < WINDOW) {
            val stride = WINDOW / (2 * half)
            for (block in 0 until WINDOW step 2 * half) {
                for (k in 0 until half) {
                    val a = block + k
                    val b = a + half
                    val wr = cosines[k * stride]
                    val wi = sines[k * stride]
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                }
            }
            half *= 2
        }
    }
}
