package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

internal enum class AccountMode { VISITOR, SIGNED_IN, OFFLINE, STORAGE_ERROR }

internal data class AccountView(val mode: AccountMode, val notice: String? = null)

internal data class AccountDiagnostic(val settings: AccountSettings?, val notice: String)

internal class AccountRepository(
    private val config: AccountConfig,
    private val vault: AccountVault,
    private val transport: AccountTransport,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    private val mutex = Mutex()
    private val views = MutableStateFlow<Map<String, AccountView>>(emptyMap())
    val view = views.asStateFlow()
    private val diagnosticMutex = Mutex()
    private val diagnostics = MutableStateFlow<AccountDiagnostic?>(null)
    val diagnostic = diagnostics.asStateFlow()

    suspend fun checkSettings() = withContext(Dispatchers.IO) {
        diagnosticMutex.withLock {
            diagnostics.value = try {
                val settings = transport.settings()
                val notice = if (settings.signupDisabled) {
                    "Servidor de login acessível. O cadastro de novas contas está fechado."
                } else {
                    "Servidor de login acessível. Opções de acesso atualizadas."
                }
                AccountDiagnostic(settings, notice)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AccountDiagnostic(null, diagnosticNotice(e))
            }
        }
    }

    suspend fun session(profileId: String): AccountSession? = transact(profileId, null) {
        val record = vault.read(profileId)
        val stored = record.tokens
        if (stored == null) {
            updateMode(profileId, AccountMode.VISITOR)
            return@transact null
        }
        val time = now()
        val tokens = if (stored.expiresAt > time + 60) stored else try {
            refresh(stored)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            when {
                e is AccountRejected && e.invalidSession -> {
                    vault.write(profileId, record.copy(tokens = null))
                    publish(profileId, AccountMode.VISITOR, "Sua sessão terminou. Entre novamente.")
                    return@transact null
                }
                stored.expiresAt > now() -> stored
                else -> {
                    updateMode(profileId, AccountMode.OFFLINE)
                    return@transact null
                }
            }
        }
        if (tokens !== stored) vault.write(profileId, record.copy(tokens = tokens))
        updateMode(profileId, AccountMode.SIGNED_IN)
        AccountSession(tokens.userId, config.origin, config.publicKey, tokens.accessToken)
    }

    suspend fun authenticate(profileId: String, email: String, password: String, signUp: Boolean) = transact(profileId, Unit) {
        val record = vault.read(profileId)
        if (record.tokens != null) return@transact
        val settings = diagnostics.value?.settings
        if (settings?.emailEnabled == false) {
            publish(profileId, AccountMode.VISITOR, ACCOUNT_EMAIL_UNAVAILABLE)
            return@transact
        }
        if (signUp && settings?.canSignUp != true) {
            val notice = if (settings?.signupDisabled == true) "O cadastro por e-mail está indisponível no piloto."
                else "Verifique as opções de acesso antes de criar uma conta."
            publish(profileId, AccountMode.VISITOR, notice)
            return@transact
        }
        val address = email.trim()
        if (!validAccountEmail(address) || password.isEmpty() || password.length > 512 || signUp && password.length < 6) {
            publish(profileId, AccountMode.VISITOR, if (signUp) "Informe um e-mail e uma senha de pelo menos 6 caracteres."
                else "Informe seu e-mail e sua senha.")
            return@transact
        }
        val body = JSONObject().put("email", address).put("password", password)
        val pending = if (signUp) AccountPending.create(now(), email = true) else null
        val path = if (pending == null) "token?grant_type=password" else {
            // Keep the verifier across process death while the confirmation e-mail is open.
            vault.write(profileId, record.copy(pending = pending))
            body.put("code_challenge", accountChallenge(pending.verifier)).put("code_challenge_method", "s256")
            "signup?${accountQuery("redirect_to" to pending.callback)}"
        }
        val result = try {
            val reply = transport.post(path, body, null)
            if (signUp && reply.isNull("access_token") && reply.isNull("refresh_token")) {
                val user = reply.optJSONObject("user") ?: reply
                require(validAccountUserId(user.getString("id")))
                null
            } else AccountTokens.fromAuth(reply, now())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (pending != null && e is AccountRejected && e.status in 400..499) vault.write(profileId, record)
            publish(profileId, AccountMode.VISITOR, authenticationNotice(e))
            return@transact
        }
        if (result == null) {
            publish(profileId, AccountMode.VISITOR, "Confira seu e-mail e abra o link de confirmação neste aparelho.")
            return@transact
        }
        saveSession(profileId, result)
    }

    suspend fun beginOAuth(profileId: String, provider: AccountProvider): String? = transact(profileId, null) {
        val record = vault.read(profileId)
        if (record.tokens != null) return@transact null
        if (diagnostics.value?.settings?.providers?.contains(provider) != true) return@transact null
        val pending = AccountPending.create(now(), email = false)
        vault.write(profileId, record.copy(pending = pending))
        publish(profileId, AccountMode.VISITOR, "Conclua o login no navegador.")
        accountAuthorizeUrl(config, provider, pending)
    }

    suspend fun finishRedirect(profileId: String, redirect: AccountRedirect, isActive: () -> Boolean): Boolean = transact(profileId, false) {
        if (!isActive()) return@transact false
        val record = vault.read(profileId)
        val pending = record.pending ?: return@transact false
        if (record.tokens != null || redirect.state != pending.state) return@transact false
        if (!pending.isCurrent(now()) || redirect.code == null) {
            vault.write(profileId, record.copy(pending = null))
            publish(profileId, AccountMode.VISITOR, "O login foi cancelado ou o link perdeu a validade. Tente novamente.")
            return@transact false
        }
        val tokens = try {
            val reply = transport.post("token?grant_type=pkce",
                JSONObject().put("auth_code", redirect.code).put("code_verifier", pending.verifier), null)
            AccountTokens.fromAuth(reply, now())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is AccountRejected && e.status in 400..499 && e.status != 429) {
                vault.write(profileId, record.copy(pending = null))
            }
            publish(profileId, AccountMode.VISITOR, "Falha ao concluir o login. Confira a conexão ou inicie o login novamente.")
            return@transact false
        }
        if (!isActive()) return@transact false
        saveSession(profileId, tokens)
        true
    }

    suspend fun logout(profileId: String) = transact(profileId, Unit) {
        val stored = runCatching { vault.read(profileId).tokens }.getOrNull()
        vault.write(profileId, AccountRecord())
        publish(profileId, AccountMode.VISITOR, "Sessão removida deste aparelho.")
        if (stored != null) {
            try {
                val tokens = if (stored.expiresAt > now()) stored else refresh(stored)
                transport.post("logout?scope=local", JSONObject(), tokens.accessToken)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e !is AccountRejected || !e.invalidSession) {
                    publish(profileId, AccountMode.VISITOR, "Sessão removida deste aparelho. A saída no servidor não foi confirmada.")
                }
            }
        }
    }

    private fun refresh(stored: AccountTokens): AccountTokens {
        val reply = transport.post("token?grant_type=refresh_token", JSONObject().put("refresh_token", stored.refreshToken), null)
        return AccountTokens.fromAuth(reply, now()).also { require(it.userId == stored.userId) }
    }

    private fun saveSession(profileId: String, tokens: AccountTokens) {
        vault.write(profileId, AccountRecord(tokens = tokens))
        publish(profileId, AccountMode.SIGNED_IN, null)
    }

    private val AccountRejected.invalidSession: Boolean
        get() = status in 400..499 && code in setOf(
            "refresh_token_not_found", "refresh_token_already_used", "session_not_found", "session_expired", "user_not_found", "user_banned"
        )

    private fun updateMode(profileId: String, mode: AccountMode) {
        publish(profileId, mode, views.value[profileId]?.notice)
    }

    private fun publish(profileId: String, mode: AccountMode, notice: String?) {
        views.value = views.value + (profileId to AccountView(mode, notice))
    }

    private suspend fun <T> transact(profileId: String, fallback: T, call: () -> T): T = withContext(Dispatchers.IO) {
        if (!validAccountProfile(profileId)) return@withContext fallback
        mutex.withLock {
            try {
                call()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                publish(profileId, AccountMode.STORAGE_ERROR, "Não foi possível carregar ou salvar a sessão neste aparelho.")
                fallback
            }
        }
    }
}

internal fun validAccountEmail(address: String): Boolean = address.length in 3..254 &&
    address.count { it == '@' } == 1 && address.first() != '@' && address.last() != '@' &&
    address.none { it.isWhitespace() || it.isISOControl() }

internal const val ACCOUNT_EMAIL_UNAVAILABLE = "O login por e-mail está desativado. Fale com quem enviou seu convite."

private fun diagnosticNotice(error: Exception): String = when (error) {
    is AccountRejected -> when (error.status) {
        in 300..399 -> "O servidor tentou redirecionar a consulta. Peça ao responsável pelo piloto para conferir a configuração."
        401, 403 -> "O servidor recusou o acesso desta instalação. Peça ao responsável pelo piloto para conferir a configuração."
        404 -> "O serviço de login não foi encontrado. Peça ao responsável pelo piloto para conferir a configuração."
        429 -> "Muitas consultas. Aguarde um pouco e tente novamente."
        in 500..599 -> "O servidor de login está temporariamente indisponível. Tente novamente mais tarde."
        else -> "O servidor de login recusou a consulta. Tente novamente ou fale com o responsável pelo piloto."
    }
    is SSLException -> "Não foi possível estabelecer uma conexão segura com o servidor de login."
    is SocketTimeoutException -> "O servidor de login demorou para responder. Confira a conexão e tente novamente."
    is IOException -> "Não foi possível consultar as opções de acesso. Confira a conexão e tente novamente."
    else -> "O servidor retornou opções de acesso inválidas. Fale com o responsável pelo piloto."
}

private fun authenticationNotice(error: Exception): String = when {
    error is IOException -> "Não foi possível conectar à conta Ouvira. Confira a conexão."
    error !is AccountRejected -> "O serviço de login retornou uma resposta inválida. Fale com o responsável pelo piloto."
    error.status == 429 -> "Muitas tentativas. Aguarde um pouco e tente novamente."
    error.code == "email_not_confirmed" -> "Confirme seu e-mail pelo link recebido. Se precisar de ajuda, fale com quem enviou seu convite."
    error.code == "invalid_credentials" || error.status == 400 && error.code == "invalid_grant" ->
        "Confira seu e-mail e sua senha. Se o problema continuar, fale com quem enviou seu convite."
    error.code == "email_provider_disabled" -> ACCOUNT_EMAIL_UNAVAILABLE
    error.code == "captcha_failed" -> "O servidor exige uma verificação adicional para entrar. Fale com o responsável pelo piloto."
    error.code == "weak_password" -> "Escolha uma senha mais forte para criar a conta."
    error.code == "signup_disabled" -> "O cadastro por e-mail está indisponível no piloto."
    error.status == 401 || error.status == 403 -> "O servidor recusou o acesso. Fale com o responsável pelo piloto."
    error.status in 500..599 -> "O servidor de login está temporariamente indisponível. Tente novamente mais tarde."
    else -> "Não foi possível continuar com a conta Ouvira. Confira seus dados ou tente novamente."
}
