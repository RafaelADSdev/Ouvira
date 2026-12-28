package app.ouvira

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Só usa sinais sintéticos: varreduras de frequência sorteadas com semente fixa. */
class AcousticMatcherTest {
    private companion object {
        const val RATE = 11025
        val signals by lazy { List(4) { signal(it + 1, 120) } }
        val references by lazy {
            signals.withIndex().associate { (i, pcm) -> "r$i" to AcousticMatcher.fingerprint(pcm) }
        }

        fun signal(seed: Int, seconds: Int): FloatArray {
            val random = Random(seed)
            val out = FloatArray(seconds * RATE)
            repeat(seconds * 7) {
                val start = random.nextInt(out.size)
                val length = (RATE * (0.08 + random.nextDouble() * 0.5)).toInt()
                val pitch = 150 * 2.0.pow(random.nextDouble() * 4.3)
                val sweep = (random.nextDouble() - 0.5) * 800
                val gain = 0.05 + random.nextDouble() * 0.12
                for (i in 0 until minOf(length, out.size - start)) {
                    val time = i.toDouble() / RATE
                    val envelope = sin(PI * i / length) * exp(-2.0 * i / length)
                    out[start + i] += (gain * envelope * sin(2 * PI * (pitch + sweep * time / 2) * time)).toFloat()
                }
            }
            return out
        }

        fun cut(pcm: FloatArray, start: Int, seconds: Int = 10) = pcm.copyOfRange(start, start + seconds * RATE)

        fun noisy(pcm: FloatArray, snrDb: Double): FloatArray {
            val random = Random(99)
            val power = pcm.sumOf { it.toDouble() * it } / pcm.size
            // Ruído uniforme em [-a, a] tem potência a²/3.
            val amplitude = sqrt(3 * power / 10.0.pow(snrDb / 10))
            return FloatArray(pcm.size) { (pcm[it] + (random.nextDouble() * 2 - 1) * amplitude).toFloat() }
        }

        fun tone(hz: Double, seconds: Int) =
            FloatArray(seconds * RATE) { (0.3 * sin(2 * PI * hz * it / RATE)).toFloat() }
    }

    private fun assertFound(index: Int, start: Int, sample: FloatArray, toleranceMs: Long = 50) {
        val match = AcousticMatcher.identify(sample, references).single()
        assertEquals("r$index", match.id)
        assertTrue("offset ${match.offsetMs}", abs(match.offsetMs - start * 1000L / RATE) <= toleranceMs)
        assertTrue("score ${match.score}", match.score in 40..100)
    }

    @Test fun findsArbitraryPositions() {
        val random = Random(5)
        repeat(12) {
            val start = random.nextInt(110 * RATE)
            assertFound(it % 4, start, cut(signals[it % 4], start))
        }
        assertFound(0, 0, cut(signals[0], 0))
        assertFound(1, 110 * RATE, cut(signals[1], 110 * RATE))
    }

    @Test fun toleratesGainNoiseAndEcho() {
        val start = 37 * RATE + 131 // Fora da grade de quadros da referência.
        val clean = cut(signals[2], start)
        assertFound(2, start, FloatArray(clean.size) { clean[it] * 0.02f })
        assertFound(2, start, FloatArray(clean.size) { clean[it] * 3f })
        assertFound(2, start, noisy(clean, 10.0))
        assertFound(2, start, noisy(clean, 5.0))
        assertFound(2, start, FloatArray(clean.size) {
            clean[it] + (if (it >= 907) 0.4f * clean[it - 907] else 0f)
        })
    }

    @Test fun cleanSampleScoresAboveNoisyOne() {
        val clean = cut(signals[0], 200_000)
        val best = AcousticMatcher.identify(clean, references).single().score
        assertTrue(best >= 95)
        assertTrue(AcousticMatcher.identify(noisy(clean, 3.0), references).single().score < best)
    }

    @Test fun acceptsSampleCrossingReferenceEdges() {
        val before = FloatArray(10 * RATE)
        signals[3].copyInto(before, 3 * RATE, 0, 7 * RATE)
        assertFound(3, 0, before)

        val short = AcousticMatcher.fingerprint(signals[3].copyOf(60 * RATE))
        val match = AcousticMatcher.identify(cut(signals[3], 53 * RATE), mapOf("curta" to short)).single()
        assertTrue(abs(match.offsetMs - 53_000) <= 50)
    }

    @Test fun onlyFirst120SecondsAreIndexed() {
        val long = signals[0] + signals[1].copyOf(20 * RATE)
        assertArrayEquals(references["r0"], AcousticMatcher.fingerprint(long))
    }

    @Test fun abstainsForUnknownSignals() {
        repeat(20) {
            assertTrue(AcousticMatcher.identify(signal(1000 + it, 10), references).isEmpty())
        }
        val random = Random(3)
        val noise = FloatArray(10 * RATE) { random.nextFloat() - 0.5f }
        assertTrue(AcousticMatcher.identify(noise, references).isEmpty())
    }

    @Test fun abstainsForSilenceAndUninformativeSound() {
        val random = Random(4)
        val inputs = listOf(
            FloatArray(0),
            cut(signals[0], 0, 4),
            FloatArray(10 * RATE),
            FloatArray(10 * RATE) { 0.5f },
            FloatArray(10 * RATE) { (random.nextFloat() - 0.5f) * 1e-5f },
            FloatArray(10 * RATE) { Float.NaN },
            FloatArray(10 * RATE) { Float.POSITIVE_INFINITY },
            tone(440.0, 10),
        )
        for ((i, pcm) in inputs.withIndex()) {
            assertEquals("entrada $i", 0, AcousticMatcher.fingerprint(pcm).size)
            assertTrue("entrada $i", AcousticMatcher.identify(pcm, references).isEmpty())
        }
        assertTrue(AcousticMatcher.identify(cut(signals[0], 0), emptyMap()).isEmpty())
    }

    @Test fun toleratesIsolatedInvalidSamples() {
        val sample = cut(signals[1], 300_000)
        sample[5000] = Float.NaN
        sample[60000] = Float.NEGATIVE_INFINITY
        assertFound(1, 300_000, sample)
    }

    @Test fun abstainsWhenDifferentRecordingsShareTheExcerpt() {
        val other = signals[1].copyOf()
        signals[0].copyInto(other, 0, 0, 70 * RATE)
        val shared = mapOf("a" to references.getValue("r0"), "b" to AcousticMatcher.fingerprint(other))
        assertTrue(AcousticMatcher.identify(cut(signals[0], 10 * RATE), shared).isEmpty())
        assertEquals("a", AcousticMatcher.identify(cut(signals[0], 90 * RATE), shared).single().id)
        assertEquals("b", AcousticMatcher.identify(cut(signals[1], 90 * RATE), shared).single().id)
    }

    @Test fun returnsEveryCopyOfTheSameRecording() {
        val delayed = FloatArray(RATE + 77) + signals[0].copyOf(100 * RATE)
        val copies = mapOf(
            "b" to references.getValue("r0"),
            "a" to references.getValue("r0"),
            "atrasada" to AcousticMatcher.fingerprint(noisy(delayed, 25.0)),
            "outra" to references.getValue("r1"),
        )
        val found = AcousticMatcher.identify(cut(signals[0], 50 * RATE), copies)
        assertEquals(setOf("a", "b", "atrasada"), found.map { it.id }.toSet())
        assertEquals(found.sortedByDescending { it.score }.map { it.score }, found.map { it.score })
        assertTrue(found.indexOfFirst { it.id == "a" } < found.indexOfFirst { it.id == "b" })
        assertTrue(abs(found.single { it.id == "atrasada" }.offsetMs - 51_007) <= 50)
    }

    @Test fun ignoresMalformedBinaries() {
        val sample = cut(signals[0], 40 * RATE)
        val good = references.getValue("r0")
        val random = Random(8)
        val broken = LinkedHashMap<String, ByteArray>()
        for (size in (0..16) + listOf(331, 332, 5000, good.size - 4, good.size - 1)) {
            broken["cortado$size"] = good.copyOf(size)
        }
        broken["sobra"] = good + 0
        for (at in listOf(0, 3, 4, 7, 8, 12, good.size - 1)) {
            broken["alterado$at"] = good.copyOf().also { it[at] = (it[at].toInt() xor 0x40).toByte() }
        }
        for (count in listOf(-1, 0, Int.MAX_VALUE, Int.MIN_VALUE, 1 shl 30)) {
            broken["total$count"] = good.copyOf().also { ByteBuffer.wrap(it).putInt(4, count) }
        }
        repeat(20) { broken["acaso$it"] = random.nextBytes(random.nextInt(12_000)) }

        for ((name, bytes) in broken) {
            assertTrue(name, AcousticMatcher.identify(sample, mapOf(name to bytes)).isEmpty())
        }
        assertEquals("bom", AcousticMatcher.identify(sample, broken + ("bom" to good)).single().id)
    }

    @Test fun fingerprintIsCompactAndDeterministic() {
        val bytes = references.getValue("r0")
        assertEquals(10_308, bytes.size)
        assertArrayEquals(bytes, AcousticMatcher.fingerprint(signals[0]))
    }

    /** Limite folgado: detecta regressão de ordem de grandeza, não mede desempenho. */
    @Test(timeout = 20_000) fun handlesFiftyFullReferences() {
        val many = (0 until 50).associate { "x$it" to references.getValue("r${it % 3}") } +
            ("alvo" to references.getValue("r3"))
        assertEquals("alvo", AcousticMatcher.identify(cut(signals[3], 70 * RATE), many).single().id)
    }
}
