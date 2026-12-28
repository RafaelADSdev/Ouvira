package app.ouvira

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal val linkedMethod = Regex("(org|collection|connect|event|share)_[a-z][a-z0-9_]{0,45}")

/** Freeze the selected device, never the bearer token. Reject stale responses too. */
internal class LinkedCloud(private val link: CloudLink, private val current: suspend () -> CloudRpc?) {
    val profile get() = link.profile
    val device get() = link.device

    private suspend fun checked() = current()
        ?: throw CloudFailure("A conta ou o vínculo mudou. Abra a sincronização novamente.")

    suspend fun call(method: String, body: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        require(linkedMethod.matches(method))
        val params = JSONObject(body.toString()).put("p_profile", profile).put("p_device", device)
        val result = checked().call(method, params)
        checked()
        result
    }
}

internal suspend fun linkedCloud(vm: LibraryModel): LinkedCloud? = withContext(Dispatchers.IO) {
    val app = vm.app
    val local = app.profiles.active
    val session = OuviraAccount.session(app, local.id) ?: return@withContext null
    val origin = session.baseUrl
    val owner = session.userId
    val binding = CloudBinding(app, origin, owner, local.id)
    val link = binding.current() ?: return@withContext null
    if (app.profiles.active !== local) return@withContext null
    LinkedCloud(link) resolve@{
        if (app.profiles.active !== local) return@resolve null
        val fresh = OuviraAccount.session(app, local.id) ?: return@resolve null
        if (fresh.baseUrl != origin || fresh.userId != owner ||
            app.profiles.active !== local || binding.current() != link) return@resolve null
        CloudHttp(origin, fresh.publicKey, fresh.accessToken)
    }
}
