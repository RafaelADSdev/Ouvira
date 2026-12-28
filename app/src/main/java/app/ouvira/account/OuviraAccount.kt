package app.ouvira

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch

object OuviraAccount {
    private val config by lazy { AccountConfig.parse(BuildConfig.OUVIRA_SUPABASE_URL, BuildConfig.OUVIRA_SUPABASE_KEY) }
    private var repository: AccountRepository? = null

    @Synchronized
    internal fun repository(context: Context): AccountRepository? {
        val settings = config ?: return null
        return repository ?: AccountRepository(settings, AndroidAccountVault(context.applicationContext, settings.origin),
            SupabaseAccountTransport(settings)).also { repository = it }
    }

    fun handleRedirect(intent: Intent, vm: LibraryModel) {
        if (intent.action != Intent.ACTION_VIEW) return
        val redirect = intent.dataString?.let(::parseAccountRedirect) ?: return
        val app = vm.app
        val account = repository(app) ?: return
        val profileId = app.profiles.active.id
        app.scope.launch {
            val signedIn = account.finishRedirect(profileId, redirect) { app.profiles.active.id == profileId }
            if (signedIn && app.profiles.active.id == profileId) vm.message("Conta Ouvira conectada neste perfil.")
        }
    }

    suspend fun session(context: Context, profileId: String): AccountSession? = repository(context)?.session(profileId)
}
