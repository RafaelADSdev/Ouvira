package app.ouvira

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MAX_REFERENCES = 50
private const val FORMAT = 0x4f555201
private const val MAX_SIGNATURE = 16 * 1024
private const val MAX_BYTES = MAX_REFERENCES * MAX_SIGNATURE
private val storedKey = Regex("[0-9a-f]{64}")

private fun String.digestKey(): String = MessageDigest.getInstance("SHA-256")
    .digest(toByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

// A local tag edit is harmless. A different recording, revision or offline copy needs reindexing.
internal fun Song.referenceKey(): String = listOf(id, source, local, revision, savedRevision,
    bytes, checksum).joinToString("\u0000").digestKey()

internal fun Song.sameReference(other: Song): Boolean =
    id == other.id && source == other.source && local == other.local && revision == other.revision &&
        savedRevision == other.savedRevision && bytes == other.bytes && checksum == other.checksum

internal fun Song.canIndex(): Boolean = fresh && !hidden && !trashed && (
    local.startsWith("file:///") || local.startsWith("file:/") && !local.startsWith("file://") ||
    local.startsWith("content://com.android.externalstorage.documents/") ||
    local.startsWith("content://com.android.providers.media.documents/") ||
    local.startsWith("content://media/") && local.substringAfter("content://media/").substringAfter('/').startsWith("audio/")
)

// Only opaque revision keys and bounded fingerprints go to disk. The activity never saves samples.
internal class RecognitionIndex(root: File, profile: String) {
    private val file = AtomicFile(File(root, "recognition-" + profile.digestKey() + ".bin"))
    private companion object { val lock = Mutex() }

    suspend fun read(): Map<String, ByteArray> = withContext(Dispatchers.IO) {
        lock.withLock {
            val stream = try { file.openRead() } catch (_: FileNotFoundException) { return@withLock emptyMap() }
            DataInputStream(stream.buffered()).use { input ->
                require(input.readInt() == FORMAT)
                val result = linkedMapOf<String, ByteArray>()
                var remaining = MAX_BYTES
                repeat(input.readInt().also { require(it in 0..MAX_REFERENCES) }) {
                    val key = input.readUTF()
                    require(key.matches(storedKey) && key !in result)
                    val length = input.readInt()
                    require(length in 1..minOf(remaining, MAX_SIGNATURE))
                    remaining -= length
                    result[key] = ByteArray(length).also { input.readFully(it) }
                }
                require(input.read() == -1)
                result
            }
        }
    }

    suspend fun replace(items: Map<String, ByteArray>, allowed: () -> Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            require(items.size in 1..MAX_REFERENCES && items.values.sumOf { it.size.toLong() } <= MAX_BYTES)
            ensureActive()
            check(allowed())
            val stream = file.startWrite()
            try {
                val out = DataOutputStream(stream.buffered())
                out.writeInt(FORMAT)
                out.writeInt(items.size)
                for ((key, bytes) in items) {
                    require(key.matches(storedKey) && bytes.size in 1..MAX_SIGNATURE)
                    out.writeUTF(key)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                }
                out.flush()
                ensureActive()
                check(allowed())
                file.finishWrite(stream)
            } catch (error: Throwable) {
                file.failWrite(stream)
                throw error
            }
        }
    }

    suspend fun clear() = clear { true }

    suspend fun clear(allowed: () -> Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureActive()
            check(allowed())
            file.delete()
            check(!file.baseFile.exists())
        }
    }
}

internal fun Ouvira.recognitionAllowed(owner: ProfileLibrary) =
    profiles.active === owner && !FamilyGate.isProtected(this, owner.id)

internal suspend fun Ouvira.readReference(owner: ProfileLibrary, expected: Song): Song? =
    withContext(Dispatchers.IO) {
        if (!recognitionAllowed(owner)) return@withContext null
        owner.db.dao().find(expected.id)?.takeIf {
            it.canIndex() && it.sameReference(expected) && permits(it) &&
                owner.travelLocal(it) != null && recognitionAllowed(owner) && permits(it)
        }
    }

// No tie-breaking by library order. A second close result needs a clearer sample.
internal fun confidentMatch(matches: List<AcousticMatch>): AcousticMatch? {
    val first = matches.firstOrNull() ?: return null
    return first.takeUnless { matches.drop(1).any { it.id != first.id && it.score >= first.score - 5 } }
}
