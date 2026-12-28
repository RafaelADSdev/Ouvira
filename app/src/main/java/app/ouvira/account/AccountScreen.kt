package app.ouvira

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun AccountScreen(vm: LibraryModel, onBack: () -> Unit, onSync: () -> Unit) {
    val account = remember(vm.app) { OuviraAccount.repository(vm.app) }
    val profileId = vm.app.profiles.active.id
    Column(Modifier.fillMaxSize()) {
        Top("Conta Ouvira", onBack)
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp).padding(top = 16.dp, bottom = LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (account == null) {
                Text("Modo visitante", style = MaterialTheme.typography.titleLarge)
                Text("Esta instalação está sem acesso à Conta Ouvira. Se você recebeu um convite, fale com quem enviou. Sua biblioteca continua disponível.")
            } else {
                AccountContent(account, profileId, { vm.app.profiles.active.id == profileId }, onSync)
            }
            Text("Recursos online", style = MaterialTheme.typography.titleMedium)
            Text("Para usar estes recursos, entre na conta e vincule este aparelho em Sincronização.")
            for ((route, title) in listOf(
                "collection" to "Sincronizar biblioteca",
                "shared" to "Seleções compartilhadas",
                "organizations" to "Organizações e grupos",
                "cloudRemote" to "Controle pela internet",
                "onlineParty" to "Festa online"
            )) {
                OutlinedButton(onClick = { vm.go(route) }, enabled = account != null,
                    modifier = Modifier.fillMaxWidth()) { Text(title) }
            }
        }
    }
}

@Composable
private fun AccountContent(account: AccountRepository, profileId: String, isActive: () -> Boolean, onSync: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by account.view.collectAsState()
    val state = states[profileId]
    val diagnostic by account.diagnostic.collectAsState()
    val settings = diagnostic?.settings
    var busy by remember(profileId) { mutableStateOf(false) }
    var browserNotice by remember(profileId) { mutableStateOf<String?>(null) }
    var email by remember(profileId) { mutableStateOf("") }
    var password by remember(profileId) { mutableStateOf("") }

    fun perform(action: suspend () -> Unit) {
        if (busy || !isActive()) return
        busy = true
        browserNotice = null
        scope.launch {
            try {
                action()
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(account, profileId) { account.session(profileId) }
    if (state == null || busy) CircularProgressIndicator(Modifier.padding(vertical = 4.dp))
    when (state?.mode) {
        null -> Text("Carregando conta…")
        AccountMode.SIGNED_IN -> {
            Text("Conta conectada", style = MaterialTheme.typography.titleLarge)
            Text("Sua conta Ouvira está conectada a este perfil local.")
            Button(onClick = { if (isActive()) onSync() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("Abrir sincronização")
            }
        }
        AccountMode.OFFLINE -> {
            Text("Conta temporariamente indisponível", style = MaterialTheme.typography.titleLarge)
            Text("Confira a conexão para recuperar a sessão deste perfil.")
            OutlinedButton(onClick = { perform { account.session(profileId) } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("Tentar novamente")
            }
        }
        AccountMode.STORAGE_ERROR -> Text("Sessão indisponível", style = MaterialTheme.typography.titleLarge)
        AccountMode.VISITOR -> {
            Text("Modo visitante", style = MaterialTheme.typography.titleLarge)
            Text("Sua biblioteca continua disponível sem conta.")
            if (settings?.emailEnabled == false) {
                Text(ACCOUNT_EMAIL_UNAVAILABLE)
            } else {
                Text("Se você já tem acesso ao piloto, entre com seu e-mail e sua senha.")
                OutlinedTextField(email, { email = it.take(254) }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text("E-mail") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                OutlinedTextField(password, { password = it.take(512) }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text("Senha") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation())
                val canSubmit = !busy && validAccountEmail(email.trim())
                fun submit(signUp: Boolean) {
                    val address = email
                    val secret = password
                    password = ""
                    perform { account.authenticate(profileId, address, secret, signUp) }
                }
                Button(onClick = { submit(false) }, enabled = canSubmit && password.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                    Text("Entrar")
                }
                if (settings?.canSignUp == true) {
                    OutlinedButton(onClick = { submit(true) }, enabled = canSubmit && password.length >= 6,
                        modifier = Modifier.fillMaxWidth()) { Text("Criar conta") }
                }
            }
            for (provider in settings?.providers.orEmpty()) {
                OutlinedButton(onClick = {
                    password = ""
                    perform {
                        val url = account.beginOAuth(profileId, provider) ?: return@perform
                        if (!isActive()) return@perform
                        val browser = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
                        try {
                            context.startActivity(browser)
                        } catch (_: ActivityNotFoundException) {
                            browserNotice = "Nenhum navegador está disponível para abrir o login."
                        } catch (_: SecurityException) {
                            browserNotice = "Não foi possível abrir o navegador para iniciar o login."
                        }
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Continuar com ${provider.label}") }
            }
        }
    }
    if (state != null && state.mode != AccountMode.VISITOR) {
        TextButton(onClick = { perform { account.logout(profileId) } }, enabled = !busy) { Text("Sair desta conta") }
    }
    (browserNotice ?: state?.notice)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (state != null) {
        OutlinedButton(onClick = { perform { account.checkSettings() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Verificar opções de acesso")
        }
        diagnostic?.let { Text(it.notice, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
