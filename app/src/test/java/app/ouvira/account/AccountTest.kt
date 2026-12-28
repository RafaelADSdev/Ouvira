package app.ouvira

import android.app.Application
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.cert.Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AccountTest {
    private val origin = "https://pilot.example.invalid"
    private val publicKey = "sb_publishable_example_only"
    private val userId = "20000000-0000-4000-8000-000000000001"
    private val otherProfile = "30000000-0000-4000-8000-000000000002"

    @Test fun configurationOnlyAcceptsHttpsAndPublicKeys() {
        assertNull(AccountConfig.parse("", ""))
        assertNull(AccountConfig.parse(origin, ""))
        assertNull(AccountConfig.parse("http://pilot.example.invalid", publicKey))
        assertNull(AccountConfig.parse("$origin/rest/v1", publicKey))
        assertNull(AccountConfig.parse("https://user@pilot.example.invalid", publicKey))
        assertNull(AccountConfig.parse("$origin:99999", publicKey))
        assertNull(AccountConfig.parse(origin, "sb_secret_example_only"))
        assertNull(AccountConfig.parse(origin, legacyKey("service_role")))
        assertEquals(origin, AccountConfig.parse("$origin/", publicKey)?.origin)
        assertEquals(legacyKey("anon"), AccountConfig.parse(origin, legacyKey("anon"))?.publicKey)
        assertEquals("AccountSession(redacted)", AccountSession(userId, origin, publicKey, "private-test-access").toString())
    }

    @Test fun providerUrlsCarryStateAndS256ChallengeWithoutVerifier() {
        val config = AccountConfig.parse(origin, publicKey)!!
        val pending = AccountPending.create(1_000L, email = false)
        val standardVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", accountChallenge(standardVerifier))
        assertNotEquals(pending.verifier, pending.state)
        val google = URI(accountAuthorizeUrl(config, AccountProvider.GOOGLE, pending))
        val microsoft = URI(accountAuthorizeUrl(config, AccountProvider.MICROSOFT, pending))
        assertEquals("/auth/v1/authorize", google.path)
        assertEquals("google", query(google, "provider"))
        assertEquals("azure", query(microsoft, "provider"))
        assertEquals("email", query(microsoft, "scopes"))
        assertEquals("s256", query(google, "code_challenge_method"))
        assertEquals(accountChallenge(pending.verifier), query(google, "code_challenge"))
        assertEquals(pending.callback, query(google, "redirect_to"))
        assertFalse(google.toString().contains(pending.verifier))
        assertFalse(google.toString().contains(publicKey))
    }

    @Test fun callbackRejectsLookalikesDuplicateParamsAndTokens() {
        val state = newAccountSecret()
        val callback = "$ACCOUNT_CALLBACK?state=$state"
        assertEquals("fake-code", parseAccountRedirect("$callback&code=fake-code")?.code)
        assertNotNull(parseAccountRedirect("$callback&error=access_denied#error=access_denied&sb="))
        for (invalid in listOf(
            "https://auth/callback?state=$state&code=fake-code",
            "app.ouvira://auth:42/callback?state=$state&code=fake-code",
            "app.ouvira://other@auth/callback?state=$state&code=fake-code",
            "app.ouvira://auth/%63allback?state=$state&code=fake-code",
            "$ACCOUNT_CALLBACK?code=fake-code",
            "$callback&st%61te=$state&code=fake-code",
            "$callback&code=a&code=b",
            "$callback&code=",
            "$callback&code=a%0Ab",
            "$callback&code=a&error=access_denied",
            "$callback&code=a#access_token=fake-token",
            "$callback&error=access_denied#refresh_token=fake-token",
            "$callback&access_token=fake-token&refresh_token=fake-refresh"
        )) assertNull(invalid, parseAccountRedirect(invalid))
    }

    @Test fun oauthPersistsVerifierAcrossRestartAndOnlyExchangesForTheOriginatingProfile() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        account.checkSettings()
        val url = account.beginOAuth("local", AccountProvider.GOOGLE)!!
        val callback = query(URI(url), "redirect_to")!!
        val pending = f.vault.read("local").pending!!
        val redirect = parseAccountRedirect("$callback&code=one-time-code")!!
        val restarted = f.repository()
        assertFalse(restarted.finishRedirect(otherProfile, redirect) { true })
        assertFalse(restarted.finishRedirect("local", redirect) { false })
        assertFalse(restarted.finishRedirect("local", AccountRedirect(newAccountSecret(), redirect.code)) { true })
        assertEquals(0, f.calls)
        f.reply = { path, body, bearer ->
            assertEquals("token?grant_type=pkce", path)
            assertEquals("one-time-code", body.getString("auth_code"))
            assertEquals(pending.verifier, body.getString("code_verifier"))
            assertNull(bearer)
            tokenReply("social-access", "social-refresh")
        }
        assertTrue(restarted.finishRedirect("local", redirect) { true })
        assertFalse(restarted.finishRedirect("local", redirect) { true })
        assertEquals(1, f.calls)
        assertEquals(userId, restarted.session("local")?.userId)
        assertEquals("social-access", restarted.session("local")?.accessToken)
        assertNull(restarted.session(otherProfile))
        assertNull(f.vault.read("local").pending)
    }

    @Test fun staleCanceledOrReplacedOAuthCannotCreateASession() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        account.checkSettings()
        account.beginOAuth("local", AccountProvider.GOOGLE)
        val first = f.vault.read("local").pending!!
        account.beginOAuth("local", AccountProvider.MICROSOFT)
        val newer = f.vault.read("local").pending!!
        assertFalse(account.finishRedirect("local", AccountRedirect(first.state, "old-code")) { true })
        assertEquals(newer.state, f.vault.read("local").pending?.state)
        assertFalse(account.finishRedirect("local", AccountRedirect(newer.state, null)) { true })
        assertNull(f.vault.read("local").pending)
        account.beginOAuth("local", AccountProvider.GOOGLE)
        val expired = f.vault.read("local").pending!!
        f.now += 601
        assertFalse(account.finishRedirect("local", AccountRedirect(expired.state, "late-code")) { true })
        assertNull(f.vault.read("local").pending)
        assertNull(account.session("local"))
        assertEquals(0, f.calls)
    }

    @Test fun signupWithoutSessionWaitsForEmailAndPasswordLoginStoresNoPassword() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        account.checkSettings()
        f.reply = { path, body, bearer ->
            assertTrue(path.startsWith("signup?redirect_to="))
            val pending = f.vault.read("local").pending!!
            val redirect = query(URI("$origin/$path"), "redirect_to")
            assertEquals(pending.callback, redirect)
            assertEquals(accountChallenge(pending.verifier), body.getString("code_challenge"))
            assertEquals("s256", body.getString("code_challenge_method"))
            assertTrue(pending.email)
            assertEquals("guest@example.invalid", body.getString("email"))
            assertNull(bearer)
            JSONObject().put("id", userId)
        }
        account.authenticate("local", " guest@example.invalid ", "fake-password", signUp = true)
        assertNull(account.session("local"))
        assertEquals(AccountMode.VISITOR, account.view.value["local"]?.mode)
        assertTrue(account.view.value["local"]?.notice.orEmpty().contains("confirmação"))
        f.reply = { path, body, _ ->
            assertEquals("token?grant_type=password", path)
            assertEquals("fake-password", body.getString("password"))
            tokenReply("password-access", "password-refresh")
        }
        account.authenticate("local", "guest@example.invalid", "fake-password", signUp = false)
        assertEquals("password-access", account.session("local")?.accessToken)
        assertNull(f.vault.read("local").pending)
        val stored = f.vault.read("local").toJson().toString()
        assertFalse(stored.contains("fake-password"))
        assertFalse(stored.contains("guest@example.invalid"))
    }

    @Test fun confirmedEmailCanCompletePkceAfterAnHour() = runBlocking {
        val f = Fixture()
        f.reply = { _, _, _ -> JSONObject().put("id", userId) }
        val account = f.repository()
        account.checkSettings()
        account.authenticate("local", "guest@example.invalid", "fake-password", signUp = true)
        val pending = f.vault.read("local").pending!!
        f.now += 3_600
        f.reply = { path, body, _ ->
            assertEquals("token?grant_type=pkce", path)
            assertEquals(pending.verifier, body.getString("code_verifier"))
            tokenReply("confirmed-access", "confirmed-refresh")
        }
        val restarted = f.repository()
        assertTrue(restarted.finishRedirect("local", AccountRedirect(pending.state, "confirmation-code")) { true })
        assertEquals("confirmed-access", restarted.session("local")?.accessToken)
    }

    @Test fun refreshRotatesOnlyOnceWhenCallersOverlap() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        f.vault.write("local", AccountRecord(AccountTokens.fromAuth(tokenReply("old", "old-refresh", 20), f.now)))
        f.reply = { path, body, bearer ->
            assertEquals("token?grant_type=refresh_token", path)
            assertEquals("old-refresh", body.getString("refresh_token"))
            assertNull(bearer)
            tokenReply("new", "new-refresh")
        }
        val sessions = (1..8).map { async { account.session("local") } }.awaitAll()
        assertTrue(sessions.all { it?.accessToken == "new" })
        assertEquals(1, f.calls)
        assertEquals("new-refresh", f.vault.read("local").tokens?.refreshToken)
    }

    @Test fun failedRefreshRetainsTheRecordUntilServerRejectsTheSession() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        f.vault.write("local", AccountRecord(AccountTokens.fromAuth(tokenReply("old", "old-refresh", 20), f.now)))
        f.reply = { _, _, _ -> throw IOException("fictitious connection failure") }
        assertEquals("old", account.session("local")?.accessToken)
        f.now += 21
        assertNull(account.session("local"))
        assertEquals(AccountMode.OFFLINE, account.view.value["local"]?.mode)
        assertEquals("old-refresh", f.vault.read("local").tokens?.refreshToken)
        f.reply = { _, _, _ -> tokenReply("another-user-access", "another-refresh").apply {
            put("user", JSONObject().put("id", "40000000-0000-4000-8000-000000000003"))
        } }
        assertNull(account.session("local"))
        assertEquals("old-refresh", f.vault.read("local").tokens?.refreshToken)
        f.reply = { _, _, _ -> throw AccountRejected(400, "refresh_token_not_found") }
        assertNull(account.session("local"))
        assertNull(f.vault.read("local").tokens)
        assertEquals(AccountMode.VISITOR, account.view.value["local"]?.mode)
    }

    @Test fun logoutClearsOnlyThisProfileBeforeCallingLocalScope() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        val tokens = AccountTokens.fromAuth(tokenReply("access-to-revoke", "refresh-to-revoke"), f.now)
        f.vault.write("local", AccountRecord(tokens, AccountPending.create(f.now, email = false)))
        f.vault.write(otherProfile, AccountRecord(tokens))
        f.reply = { path, _, bearer ->
            assertEquals("logout?scope=local", path)
            assertEquals("access-to-revoke", bearer)
            assertNull(f.vault.read("local").tokens)
            assertNull(f.vault.read("local").pending)
            throw IOException("fictitious offline logout")
        }
        account.logout("local")
        assertEquals(1, f.calls)
        assertNull(account.session("local"))
        assertEquals("access-to-revoke", account.session(otherProfile)?.accessToken)
        assertEquals(AccountMode.VISITOR, account.view.value["local"]?.mode)
    }

    @Test fun visitorCanEnterWithPasswordBeforeAnySettingsCheck() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        assertNull(account.session("local"))
        assertNull(account.diagnostic.value)
        assertNull(account.beginOAuth("local", AccountProvider.GOOGLE))
        account.authenticate("local", "guest@example.invalid", "fake-password", signUp = true)
        assertNull(f.vault.read("local").pending)
        assertEquals(0, f.calls)
        assertEquals(0, f.settingsCalls)
        f.reply = { path, body, bearer ->
            assertEquals("token?grant_type=password", path)
            assertEquals(setOf("email", "password"), body.keys().asSequence().toSet())
            assertEquals("guest@example.invalid", body.getString("email"))
            assertEquals(" padded password ", body.getString("password"))
            assertNull(bearer)
            tokenReply("password-access", "password-refresh")
        }
        account.authenticate("local", " guest@example.invalid ", " padded password ", signUp = false)
        assertEquals("password-access", account.session("local")?.accessToken)
        assertEquals(1, f.calls)
        assertEquals(0, f.settingsCalls)
    }

    @Test fun closedPilotEnablesOnlyReportedProvidersAndStillAllowsInvitedPasswordLogin() = runBlocking {
        val f = Fixture()
        f.settingsReply = {
            AccountSettings.fromJson(JSONObject("""{"disable_signup":true,"external":{"email":true,"google":false,"azure":true}}"""))
        }
        val account = f.repository()
        account.checkSettings()
        val settings = account.diagnostic.value!!.settings!!
        assertTrue(settings.signupDisabled)
        assertFalse(settings.canSignUp)
        assertEquals(setOf(AccountProvider.MICROSOFT), settings.providers)
        account.authenticate("local", "guest@example.invalid", "fake-password", signUp = true)
        assertNull(account.beginOAuth("local", AccountProvider.GOOGLE))
        assertNull(f.vault.read("local").pending)
        assertEquals(0, f.calls)
        assertNotNull(account.beginOAuth("local", AccountProvider.MICROSOFT))
        f.reply = { path, _, _ ->
            assertEquals("token?grant_type=password", path)
            tokenReply("invited-access", "invited-refresh")
        }
        account.authenticate("local", "guest@example.invalid", "fake-password", signUp = false)
        assertEquals("invited-access", account.session("local")?.accessToken)
    }

    @Test fun onlyJsonBooleansEnableProvidersAndEmailMayBeDisabledSeparately() = runBlocking {
        val f = Fixture()
        f.settingsReply = {
            AccountSettings.fromJson(JSONObject("""{"disable_signup":false,"external":{"email":false,"google":"true","microsoft":true}}"""))
        }
        val account = f.repository()
        account.checkSettings()
        val settings = account.diagnostic.value!!.settings!!
        assertEquals(false, settings.emailEnabled)
        assertFalse(settings.canSignUp)
        assertTrue(settings.providers.isEmpty())
        account.authenticate("local", "guest@example.invalid", "fake-password", signUp = false)
        assertEquals(0, f.calls)
        assertEquals(ACCOUNT_EMAIL_UNAVAILABLE, account.view.value["local"]?.notice)
    }

    @Test fun failedSettingsCheckClearsOptionsWithoutChangingTheSessionOrShowingRawErrors() = runBlocking {
        val f = Fixture()
        val account = f.repository()
        account.checkSettings()
        assertTrue(account.diagnostic.value!!.settings!!.canSignUp)
        f.vault.write("local", AccountRecord(AccountTokens.fromAuth(tokenReply("existing-access", "existing-refresh"), f.now)))
        assertEquals("existing-access", account.session("local")?.accessToken)
        f.settingsReply = { throw IOException("Unexpected response with key $publicKey") }
        account.checkSettings()
        val diagnostic = account.diagnostic.value!!
        assertNull(diagnostic.settings)
        assertFalse(diagnostic.notice.contains(publicKey))
        assertEquals(AccountMode.SIGNED_IN, account.view.value["local"]?.mode)
        assertEquals("existing-access", account.session("local")?.accessToken)
        assertNull(account.session(otherProfile))
        assertEquals(AccountMode.VISITOR, account.view.value[otherProfile]?.mode)
        assertEquals(0, f.calls)
        assertEquals(2, f.settingsCalls)
    }

    @Test fun settingsUsesOnlyThePublicKeyAndRejectsRedirectsWithoutReadingTheirBody() {
        val connections = mutableListOf<FakeHttps>()
        val data = """{"disable_signup":true,"external":{"email":true,"google":true,"azure":false}}"""
        val transport = SupabaseAccountTransport(AccountConfig.parse(origin, publicKey)!!) { url ->
            FakeHttps(url, if (connections.isEmpty()) 200 else 302, data).also(connections::add)
        }
        assertEquals(setOf(AccountProvider.GOOGLE), transport.settings().providers)
        val connection = connections.single()
        assertEquals("$origin/auth/v1/settings", connection.url.toString())
        assertEquals("GET", connection.requestMethod)
        assertEquals(publicKey, connection.getRequestProperty("apikey"))
        assertNull(connection.getRequestProperty("Authorization"))
        assertEquals("application/json", connection.getRequestProperty("Accept"))
        assertFalse(connection.doOutput)
        assertFalse(connection.useCaches)
        assertFalse(connection.instanceFollowRedirects)
        assertEquals(10_000, connection.connectTimeout)
        assertEquals(10_000, connection.readTimeout)
        assertTrue(connection.disconnected)
        assertEquals(302, assertThrows(AccountRejected::class.java) { transport.settings() }.status)
        assertEquals(2, connections.size)
        assertFalse(connections.last().bodyRead)
        assertTrue(connections.last().disconnected)
    }

    @Test fun settingsRejectsOversizedOrMalformedResponses() {
        val samples = listOf(
            """{"disable_signup":true,"external":{}}""" + " ".repeat(ACCOUNT_SETTINGS_MAX_BYTES),
            """{"disable_signup":"false","external":{"google":true}}""",
            """{"disable_signup":false,"external":[]}"""
        )
        for (sample in samples) {
            val connection = FakeHttps(URI(origin).toURL(), 200, sample)
            val transport = SupabaseAccountTransport(AccountConfig.parse(origin, publicKey)!!) { connection }
            assertThrows(Exception::class.java) { transport.settings() }
            assertTrue(connection.disconnected)
        }
    }

    @Test fun passwordGrantSurfacesStructuredGoTrueErrorsWithoutEchoingTheirText() = runBlocking {
        for ((header, data, guidance) in listOf(
            Triple(null, """{"code":400,"error_code":"invalid_credentials","msg":"private-detail"}""", "Confira seu e-mail"),
            Triple(null, """{"code":"email_not_confirmed","message":"private-detail"}""", "Confirme seu e-mail"),
            Triple("email_provider_disabled", """{"error_description":"private-detail"}""", "O login por e-mail está desativado"),
            Triple(null, """{"error":"invalid_grant","error_description":"private-detail"}""", "Confira seu e-mail")
        )) {
            val config = AccountConfig.parse(origin, publicKey)!!
            lateinit var connection: FakeHttps
            val transport = SupabaseAccountTransport(config) { url ->
                FakeHttps(url, 400, data, header).also { connection = it }
            }
            val account = AccountRepository(config, Fixture().vault, transport)
            account.authenticate("local", "guest@example.invalid", "fake-password", signUp = false)
            val notice = account.view.value["local"]?.notice.orEmpty()
            assertTrue(notice.contains(guidance))
            assertFalse(notice.contains("private-detail"))
            assertEquals("$origin/auth/v1/token?grant_type=password", connection.url.toString())
            assertEquals("POST", connection.requestMethod)
            assertEquals(publicKey, connection.getRequestProperty("apikey"))
            assertNull(connection.getRequestProperty("Authorization"))
            assertEquals("application/json; charset=utf-8", connection.getRequestProperty("Content-Type"))
            assertEquals("fake-password", JSONObject(connection.payload.toString("UTF-8")).getString("password"))
            assertTrue(connection.disconnected)
        }
    }

    private class FakeHttps(url: URL, private val status: Int, private val data: String,
        private val errorCode: String? = null) : HttpsURLConnection(url) {
        var bodyRead = false
        var disconnected = false
        val payload = ByteArrayOutputStream()
        override fun connect() = error("This test must remain offline")
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = if (name == "x-sb-error-code") errorCode else null
        override fun getInputStream() = data.byteInputStream().also { bodyRead = true }
        override fun getErrorStream() = data.byteInputStream().also { bodyRead = true }
        override fun getOutputStream() = payload
    }

    private fun legacyKey(role: String): String {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"role\":\"$role\"}".toByteArray())
        return "header.$payload.signature"
    }

    private fun query(uri: URI, name: String): String? = uri.rawQuery?.split('&')?.firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") }

    private fun tokenReply(access: String, refresh: String, expiresIn: Long = 3600) = JSONObject()
        .put("access_token", access).put("refresh_token", refresh).put("token_type", "bearer")
        .put("expires_in", expiresIn).put("user", JSONObject().put("id", userId))

    private inner class Fixture {
        var now = 10_000L
        var calls = 0
        var settingsCalls = 0
        var settingsReply: () -> AccountSettings = {
            AccountSettings.fromJson(JSONObject("""{"disable_signup":false,"external":{"email":true,"google":true,"azure":true}}"""))
        }
        var reply: (String, JSONObject, String?) -> JSONObject = { _, _, _ -> error("Unexpected transport call") }
        val vault = object : AccountVault {
            private val records = mutableMapOf<String, AccountRecord>()
            override fun read(profileId: String) = records[profileId] ?: AccountRecord()
            override fun write(profileId: String, record: AccountRecord) {
                // Round-trip the same payload Android encrypts before writing it.
                records[profileId] = AccountRecord.fromJson(JSONObject(record.toJson().toString()))
            }
        }

        fun repository() = AccountRepository(AccountConfig.parse(origin, publicKey)!!, vault, object : AccountTransport {
            override fun settings(): AccountSettings {
                settingsCalls++
                return settingsReply()
            }
            override fun post(path: String, body: JSONObject, accessToken: String?): JSONObject {
                calls++
                return reply(path, body, accessToken)
            }
        }, { now })
    }
}
