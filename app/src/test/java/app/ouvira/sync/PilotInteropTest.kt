package app.ouvira

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

// Explicitly opt in after creating a disposable account with interop.mjs.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PilotInteropTest {
    @Test fun receivesWebQueueOnThirdDevice() {
        val path = System.getenv("OUVIRA_INTEROP_CREDENTIALS")
        assumeTrue(!path.isNullOrBlank())
        val config = requireNotNull(AccountConfig.parse(BuildConfig.OUVIRA_SUPABASE_URL, BuildConfig.OUVIRA_SUPABASE_KEY))
        val credentials = JSONObject(File(requireNotNull(path)).readText())
        val email = credentials.getString("email")
        require(email.startsWith("pilot-") && email.endsWith("@ouvira.invalid") && validAccountEmail(email))
        val auth = SupabaseAccountTransport(config)
        val settings = auth.settings()
        check(settings.emailEnabled == true && settings.signupDisabled && settings.providers.isEmpty())
        val payload = JSONObject().put("email", email).put("password", credentials.getString("password"))
        val session = AccountTokens.fromAuth(auth.post("token?grant_type=password", payload, null), System.currentTimeMillis()/1000)
        try {
            check(session.userId == credentials.getString("id"))
            runBlocking {
                val api = CloudHttp(config.origin, config.publicKey, session.accessToken)
                val profile = api.profiles().single()
                check(profile.name == "Interop")
                val link = api.register(profile.id, profile.name, syncId(), "Android JVM")
                check(link.devices(api).count { !it.revoked } == 3)
                val page = api.call("pull", link.params().put("p_after", 0))
                val queue = requireNotNull(CloudDoc.parse(page.getJSONArray("documents").getJSONObject(0)).body)
                check(queue.items.map { it.title } == listOf("A", "B", "A"))
                check(queue.positionMs == 7000L && queue.repeat == 1 && queue.current == 2)
            }
        } finally { auth.post("logout?scope=local", JSONObject(), session.accessToken) }
    }
}
