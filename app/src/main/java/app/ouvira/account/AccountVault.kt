package app.ouvira

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class AccountRecord(val tokens: AccountTokens? = null, val pending: AccountPending? = null) {
    fun toJson() = JSONObject().put("session", tokens?.toJson()).put("pending", pending?.toJson())

    companion object {
        fun fromJson(json: JSONObject) = AccountRecord(
            json.optJSONObject("session")?.let(AccountTokens::fromJson),
            json.optJSONObject("pending")?.let(AccountPending::fromJson)
        )
    }
}

internal interface AccountVault {
    fun read(profileId: String): AccountRecord
    fun write(profileId: String, record: AccountRecord)
}

internal class AndroidAccountVault(context: Context, private val origin: String) : AccountVault {
    private val directory = File(context.noBackupFilesDir, "ouvira-account")
    private val keyAlias = "ouvira.account.v1"

    override fun read(profileId: String): AccountRecord {
        val file = file(profileId)
        val encrypted = try {
            file.openRead().use { input ->
                val bytes = input.readAccountBytes()
                require(bytes.size >= 30 && bytes[0].toInt() == 1)
                bytes
            }
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return AccountRecord()
        }
        val secret = keyStore().getKey(keyAlias, null) as? SecretKey ?: throw IOException()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, encrypted, 1, 12))
        cipher.updateAAD(associatedData(profileId))
        val clear = cipher.doFinal(encrypted, 13, encrypted.size - 13)
        return try {
            AccountRecord.fromJson(JSONObject(String(clear, Charsets.UTF_8)))
        } finally {
            clear.fill(0)
        }
    }

    override fun write(profileId: String, record: AccountRecord) {
        val file = file(profileId)
        if (record.tokens == null && record.pending == null) {
            file.delete()
            require(listOf("", ".new", ".bak").none { File(file.baseFile.path + it).exists() })
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, loadOrCreateKey())
        require(cipher.iv.size == 12)
        cipher.updateAAD(associatedData(profileId))
        val clear = record.toJson().toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            byteArrayOf(1) + cipher.iv + cipher.doFinal(clear)
        } finally {
            clear.fill(0)
        }
        val output = file.startWrite()
        try {
            output.write(encrypted)
            output.fd.sync()
            file.finishWrite(output)
            // AtomicFile may log a failed rename instead of throwing.
            check(file.openRead().use { it.readAccountBytes(encrypted.size).contentEquals(encrypted) })
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    private fun file(profileId: String): AtomicFile {
        require(validAccountProfile(profileId))
        return AtomicFile(File(directory, "$profileId.bin"))
    }

    private fun associatedData(profileId: String) = "ouvira.account.v1\u0000$origin\u0000$profileId".toByteArray(Charsets.UTF_8)

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun loadOrCreateKey(): SecretKey {
        val key = keyStore().getKey(keyAlias, null) as? SecretKey
        if (key != null) return key
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }
}
