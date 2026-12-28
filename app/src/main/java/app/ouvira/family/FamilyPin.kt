package app.ouvira

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

private const val PIN_ITERATIONS = 600_000
private const val PIN_SALT_BYTES = 16
private const val PIN_HASH_BYTES = 32
private const val FIRST_LOCKOUT_ATTEMPT = 5
private const val MAX_PIN_ATTEMPTS = 12
private const val MAX_LOCKOUT_MS = 3_600_000L

internal fun validFamilyPin(chars: CharArray): Boolean = chars.size in 6..12 && chars.all { it in '0'..'9' }

internal data class FamilyClock(val wall: Long, val elapsed: Long, val boot: Int)

internal data class FamilyAttempts(
    val failures: Int = 0,
    val delay: Long = 0,
    val wall: Long = 0,
    val elapsed: Long = 0,
    val boot: Int = -1
) {
    init {
        require(failures in 0..MAX_PIN_ATTEMPTS && delay in 0..MAX_LOCKOUT_MS && elapsed >= 0)
    }

    fun remaining(now: FamilyClock): Long {
        if (delay == 0L) return 0
        val elapsedSinceAttempt = if (boot >= 0 && boot == now.boot) now.elapsed - elapsed else now.wall - wall
        return delay - elapsedSinceAttempt.coerceIn(0L, delay)
    }

    fun reserve(now: FamilyClock): FamilyAttempts {
        val count = (failures + 1).coerceAtMost(MAX_PIN_ATTEMPTS)
        val delay = if (count < FIRST_LOCKOUT_ATTEMPT) 0 else
            (30_000L shl (count - FIRST_LOCKOUT_ATTEMPT)).coerceAtMost(MAX_LOCKOUT_MS)
        return FamilyAttempts(count, delay, now.wall, now.elapsed, now.boot)
    }

    fun encode(): JSONObject = JSONObject().put("failures", failures).put("delay", delay)
        .put("wall", wall).put("elapsed", elapsed).put("boot", boot)

    companion object {
        fun decode(json: JSONObject): FamilyAttempts = FamilyAttempts(json.getInt("failures"),
            json.getLong("delay"), json.getLong("wall"), json.getLong("elapsed"), json.getInt("boot"))
    }
}

internal class FamilyPinRecord private constructor(
    private val salt: ByteArray,
    private val hash: ByteArray,
    val attempts: FamilyAttempts
) {
    fun verifies(pin: CharArray): Boolean {
        val candidate = derive(pin, salt)
        return try { MessageDigest.isEqual(hash, candidate) } finally { candidate.fill(0) }
    }

    fun withAttempts(value: FamilyAttempts) = FamilyPinRecord(salt, hash, value)

    fun encode(): String = JSONObject().put("version", 1)
        .put("salt", Base64.getEncoder().encodeToString(salt))
        .put("hash", Base64.getEncoder().encodeToString(hash))
        .put("attempts", attempts.encode()).toString()

    companion object {
        fun create(pin: CharArray): FamilyPinRecord {
            require(validFamilyPin(pin))
            val salt = ByteArray(PIN_SALT_BYTES).also { SecureRandom().nextBytes(it) }
            return FamilyPinRecord(salt, derive(pin, salt), FamilyAttempts())
        }

        fun decode(raw: String): FamilyPinRecord {
            val json = JSONObject(raw)
            require(json.getInt("version") == 1)
            val salt = Base64.getDecoder().decode(json.getString("salt"))
            val hash = Base64.getDecoder().decode(json.getString("hash"))
            require(salt.size == PIN_SALT_BYTES && hash.size == PIN_HASH_BYTES)
            return FamilyPinRecord(salt, hash, FamilyAttempts.decode(json.getJSONObject("attempts")))
        }

        private fun derive(pin: CharArray, salt: ByteArray): ByteArray {
            val spec = PBEKeySpec(pin, salt, PIN_ITERATIONS, PIN_HASH_BYTES * 8)
            return try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }
    }
}
