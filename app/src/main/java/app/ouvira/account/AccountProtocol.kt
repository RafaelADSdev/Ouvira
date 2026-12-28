package app.ouvira

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

internal const val ACCOUNT_CALLBACK = "app.ouvira://auth/callback"
internal const val ACCOUNT_MAX_BYTES = 256 * 1024
internal const val ACCOUNT_SETTINGS_MAX_BYTES = 16 * 1024

data class AccountSession(val userId: String, val baseUrl: String, val publicKey: String, val accessToken: String) {
    override fun toString() = "AccountSession(redacted)"
}

internal class AccountConfig private constructor(val origin: String, val publicKey: String) {
    companion object {
        fun parse(url: String, key: String): AccountConfig? = runCatching {
            val uri = URI(url.trim())
            require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null)
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            require(uri.rawPath in listOf("", "/") && uri.port in -1..65535 && uri.port != 0)
            require(!uri.rawAuthority.endsWith(':'))
            val publicKey = key.trim()
            require(isPublicKey(publicKey))
            val port = if (uri.port in listOf(-1, 443)) "" else ":${uri.port}"
            AccountConfig("https://${uri.host.lowercase()}$port", publicKey)
        }.getOrNull()

        private fun isPublicKey(key: String): Boolean {
            if (key.matches(Regex("sb_publishable_[A-Za-z0-9_-]{8,512}"))) return true
            if (key.length > 4096) return false
            val parts = key.split('.')
            if (parts.size != 3 || parts.any { !it.matches(Regex("[A-Za-z0-9_-]+")) }) return false
            // This classifies trusted build configuration. Supabase authenticates the key.
            val payload = JSONObject(String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8))
            return payload.optString("role") == "anon"
        }
    }
}

internal enum class AccountProvider(val wireName: String, val label: String) {
    GOOGLE("google", "Google"),
    MICROSOFT("azure", "Microsoft")
}

internal class AccountSettings private constructor(
    val signupDisabled: Boolean,
    val emailEnabled: Boolean?,
    val providers: Set<AccountProvider>
) {
    val canSignUp get() = !signupDisabled && emailEnabled == true

    companion object {
        fun fromJson(json: JSONObject): AccountSettings {
            val signupDisabled = requireNotNull(json.opt("disable_signup") as? Boolean)
            val external = json.getJSONObject("external")
            val providers = AccountProvider.entries.filterTo(mutableSetOf()) {
                (external.opt(it.wireName) as? Boolean) == true
            }
            return AccountSettings(signupDisabled, external.opt("email") as? Boolean, providers)
        }
    }
}

private val accountIdPattern = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
private val pkceSecretPattern = Regex("[A-Za-z0-9_-]{43}")
private val callbackCodePattern = Regex("[A-Za-z0-9._~-]{1,512}")
private val errorFields = setOf("error", "error_code", "error_description")
private val random = SecureRandom()

internal fun validAccountUserId(id: String) = accountIdPattern.matches(id)

internal fun validAccountProfile(id: String) = id == "local" || validAccountUserId(id)

internal fun newAccountSecret(): String = ByteArray(32).also(random::nextBytes).base64Url()

internal fun accountChallenge(verifier: String): String =
    MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)).base64Url()

private fun ByteArray.base64Url() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

internal fun accountQuery(vararg pairs: Pair<String, String>) = pairs.joinToString("&") { (name, value) ->
    "$name=${URLEncoder.encode(value, "UTF-8")}"
}

internal class AccountPending(val verifier: String, val state: String, val startedAt: Long, val email: Boolean) {
    val callback get() = "$ACCOUNT_CALLBACK?state=$state"

    fun isCurrent(now: Long): Boolean {
        val lifetime = if (email) 86_400L else 600L
        return startedAt in (now - lifetime)..now
    }

    fun toJson() = JSONObject().put("verifier", verifier).put("state", state)
        .put("startedAt", startedAt).put("email", email)

    companion object {
        fun create(now: Long, email: Boolean) = AccountPending(newAccountSecret(), newAccountSecret(), now, email)

        fun fromJson(json: JSONObject) = AccountPending(
            json.getString("verifier").also { require(pkceSecretPattern.matches(it)) },
            json.getString("state").also { require(pkceSecretPattern.matches(it)) },
            json.getLong("startedAt"), json.getBoolean("email")
        )
    }
}

internal fun accountAuthorizeUrl(config: AccountConfig, provider: AccountProvider, pending: AccountPending): String {
    val params = mutableListOf(
        "provider" to provider.wireName,
        "redirect_to" to pending.callback,
        "code_challenge" to accountChallenge(pending.verifier),
        "code_challenge_method" to "s256"
    )
    if (provider == AccountProvider.MICROSOFT) params += "scopes" to "email"
    return "${config.origin}/auth/v1/authorize?${accountQuery(*params.toTypedArray())}"
}

internal class AccountRedirect(val state: String, val code: String?)

internal fun parseAccountRedirect(raw: String): AccountRedirect? = runCatching {
    require(raw.length <= 4096)
    val uri = URI(raw)
    require(uri.scheme == "app.ouvira" && uri.rawAuthority == "auth" && uri.rawPath == "/callback")
    val query = readAccountQuery(requireNotNull(uri.rawQuery))
    val state = requireNotNull(query["state"]).also { require(pkceSecretPattern.matches(it)) }
    val code = query["code"]
    if (code != null) {
        require(uri.rawFragment == null && query.keys == setOf("state", "code") && callbackCodePattern.matches(code))
    } else {
        require(query.keys.all { it == "state" || it in errorFields })
        require(!query["error"].isNullOrEmpty() || !query["error_code"].isNullOrEmpty())
        // Supabase may duplicate error fields in the fragment. It never supplies a valid code there.
        require(uri.rawFragment?.let { readAccountQuery(it).keys.all { name -> name in errorFields || name == "sb" } } != false)
    }
    AccountRedirect(state, code)
}.getOrNull()

private fun readAccountQuery(query: String): Map<String, String> = buildMap {
    for (pair in query.split('&')) {
        val separator = pair.indexOf('=')
        require(separator > 0)
        val name = URLDecoder.decode(pair.substring(0, separator), "UTF-8")
        val value = URLDecoder.decode(pair.substring(separator + 1), "UTF-8")
        require(put(name, value) == null)
    }
}

internal class AccountTokens(val userId: String, val accessToken: String, val refreshToken: String, val expiresAt: Long) {
    fun toJson() = JSONObject().put("userId", userId).put("access", accessToken)
        .put("refresh", refreshToken).put("expiresAt", expiresAt)

    companion object {
        fun fromAuth(json: JSONObject, now: Long): AccountTokens {
            require(json.getString("token_type").equals("bearer", ignoreCase = true))
            val user = json.getJSONObject("user")
            require(!user.optBoolean("is_anonymous"))
            val lifetime = json.getLong("expires_in").also { require(it in 1..604_800) }
            return checked(user.getString("id"), json.getString("access_token"), json.getString("refresh_token"), now + lifetime)
        }

        fun fromJson(json: JSONObject) = checked(json.getString("userId"), json.getString("access"),
            json.getString("refresh"), json.getLong("expiresAt"))

        private fun checked(id: String, access: String, refresh: String, expires: Long): AccountTokens {
            require(validAccountUserId(id))
            require(validToken(access, 24_576) && validToken(refresh, 4096) && expires > 0L)
            return AccountTokens(id, access, refresh, expires)
        }

        private fun validToken(value: String, max: Int) = value.length in 1..max && value.all { it in '!'..'~' }
    }
}

internal class AccountRejected(val status: Int, val code: String?) : Exception()

internal interface AccountTransport {
    fun settings(): AccountSettings
    fun post(path: String, body: JSONObject, accessToken: String?): JSONObject
}

internal class SupabaseAccountTransport(
    private val config: AccountConfig,
    private val openHttps: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection }
) : AccountTransport {
    override fun settings(): AccountSettings {
        val connection = open("settings", "GET")
        try {
            val status = connection.responseCode
            if (status != 200) throw AccountRejected(status, null)
            val response = connection.inputStream.use {
                it.readAccountBytes(ACCOUNT_SETTINGS_MAX_BYTES).decodeToString(throwOnInvalidSequence = true)
            }
            return AccountSettings.fromJson(JSONObject(response))
        } finally {
            connection.disconnect()
        }
    }

    override fun post(path: String, body: JSONObject, accessToken: String?): JSONObject {
        val connection = open(path, "POST")
        try {
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (accessToken != null) connection.setRequestProperty("Authorization", "Bearer $accessToken")
            connection.doOutput = true
            val payload = body.toString().toByteArray(Charsets.UTF_8)
            try {
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
            } finally {
                payload.fill(0)
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val code = connection.getHeaderField("x-sb-error-code")?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        connection.errorStream?.use {
                            val error = JSONObject(it.readAccountBytes().decodeToString())
                            sequenceOf("error_code", "code", "error")
                                .mapNotNull { field -> (error.opt(field) as? String)?.takeIf(String::isNotBlank) }
                                .firstOrNull()
                        }
                    }.getOrNull()
                throw AccountRejected(status, code)
            }
            val response = connection.inputStream.use { it.readAccountBytes().decodeToString() }
            return if (response.isBlank()) JSONObject() else JSONObject(response)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(path: String, method: String): HttpsURLConnection =
        openHttps(URI("${config.origin}/auth/v1/$path").toURL()).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("apikey", config.publicKey)
            setRequestProperty("Accept", "application/json")
        }
}

internal fun InputStream.readAccountBytes(limit: Int = ACCOUNT_MAX_BYTES): ByteArray {
    val bytes = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val size = read(chunk)
        if (size == -1) break
        require(bytes.size() + size <= limit)
        bytes.write(chunk, 0, size)
    }
    return bytes.toByteArray()
}
