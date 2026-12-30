package app.ouvira

import androidx.compose.material.icons.rounded.*
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private val CardButtonShape = RoundedCornerShape(16.dp)
private val CardButtonPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp)

@Composable
internal fun CardButton(text: String, icon: ImageVector?, enabled: Boolean, modifier: Modifier = Modifier.fillMaxWidth(),
    outlined: Boolean = false, click: () -> Unit) {
    val content: @Composable () -> Unit = {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, fontWeight = FontWeight.SemiBold)
    }
    if (outlined) OutlinedButton(click, modifier, enabled, shape = CardButtonShape, contentPadding = CardButtonPadding) { content() }
    else Button(click, modifier, enabled, shape = CardButtonShape, contentPadding = CardButtonPadding) { content() }
}

@Composable
fun AccountScreen(vm: LibraryModel, onBack: () -> Unit, onSync: () -> Unit) {
    val account = remember(vm.app) { OuviraAccount.repository(vm.app) }
    val profile = vm.app.profiles.active
    val profileId = profile.id
    val profileName = remember(profileId) { vm.app.profiles.list()[profileId].orEmpty() }
    Column(Modifier.fillMaxSize()) {
        Top("Conta Ouvira", onBack)
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(top = 8.dp, bottom = LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (account == null) {
                AccountCard(highlight = true) {
                    CardHeader(I.PersonOutline, "Modo visitante", profileLine(profileName), badge = 52)
                    Label("Esta instalação está sem acesso à Conta Ouvira. Se você recebeu um convite, fale com quem enviou. " +
                        "Sua biblioteca continua disponível.", 14, muted, lines = 6)
                }
            } else {
                AccountContent(account, profileId, profileName, { vm.app.profiles.active.id == profileId }, onSync)
            }
            if (!FamilyGate.isProtected(vm.app, profileId)) {
                androidx.compose.runtime.key(profile) { GoogleBackupSection(vm.app, profile) }
            }
            val signedIn = account?.view?.collectAsState()?.value?.get(profileId)?.mode == AccountMode.SIGNED_IN
            if (account == null || signedIn) OnlineFeatures(enabled = account != null, vm::go)
        }
    }
}

private fun profileLine(name: String) = if (name.isBlank()) "Perfil local" else "Perfil local · $name"

@Composable
private fun OnlineFeatures(enabled: Boolean, go: (String) -> Unit) {
    AccountCard(padding = PaddingValues(vertical = 20.dp)) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            CardHeader(I.Public, "Recursos online",
                if (enabled) "Vincule este aparelho em Sincronização para ativar." else "Disponíveis em instalações com acesso à Conta Ouvira.")
        }
        Column {
            CardLink(I.LibraryMusic, "Sincronizar biblioteca", "Coleção igual em todos os aparelhos", enabled) { go("collection") }
            CardLink(I.Share, "Seleções compartilhadas", "Envie e receba listas de músicas", enabled) { go("shared") }
            CardLink(I.Groups, "Organizações e grupos", "Coleções em conjunto com outras pessoas", enabled) { go("organizations") }
            CardLink(I.SettingsRemote, "Controle pela internet", "Comande outro aparelho de longe", enabled) { go("cloudRemote") }
            CardLink(I.Celebration, "Festa online", "Ouça junto com amigos em tempo real", enabled) { go("onlineParty") }
        }
    }
}

@Composable
private fun AccountContent(account: AccountRepository, profileId: String, profileName: String, isActive: () -> Boolean, onSync: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by account.view.collectAsState()
    val state = states[profileId]
    val diagnostic by account.diagnostic.collectAsState()
    val settings = diagnostic?.settings
    var busy by remember(profileId) { mutableStateOf(false) }
    var browserNotice by remember(profileId, state?.mode) { mutableStateOf<String?>(null) }
    var showEmail by remember(profileId, state?.mode) { mutableStateOf(false) }
    var email by remember(profileId, state?.mode) { mutableStateOf("") }
    var password by remember(profileId, state?.mode) { mutableStateOf("") }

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
    val error = MaterialTheme.colorScheme.error
    AccountCard(highlight = state?.mode == AccountMode.SIGNED_IN || state?.mode == AccountMode.VISITOR) {
        val line = profileLine(profileName)
        when (state?.mode) {
            null -> CardHeader(I.HourglassEmpty, "Carregando conta…", line, badge = 52)
            AccountMode.SIGNED_IN -> {
                CardHeader(I.CloudDone, "Conta conectada", line, badge = 52) { StatusPill("Ativa", AccountOk) }
                Label("Sua conta Ouvira está ligada a este perfil. Abra a sincronização para levar filas e a coleção a outros aparelhos.",
                    14, muted, lines = 5)
                CardButton("Abrir sincronização", I.Sync, !busy) { if (isActive()) onSync() }
            }
            AccountMode.OFFLINE -> {
                CardHeader(I.CloudOff, "Conta indisponível", line, tint = error, badge = 52) { StatusPill("Offline", error) }
                Label("Confira a conexão para recuperar a sessão deste perfil.", 14, muted, lines = 4)
                CardButton("Tentar novamente", I.Refresh, !busy, outlined = true) { perform { account.session(profileId) } }
            }
            AccountMode.STORAGE_ERROR ->
                CardHeader(I.ErrorOutline, "Sessão indisponível", line, tint = error, badge = 52)
            AccountMode.VISITOR -> {
                CardHeader(I.AccountCircle, "Entre na sua conta", line, badge = 52)
                Label("Use o e-mail do convite para sincronizar sua coleção e suas filas. Você também pode continuar como visitante.",
                    14, muted, lines = 5)
                ProviderChoices(!busy) { provider ->
                    password = ""
                    perform {
                        account.checkSettings()
                        if (!isActive()) return@perform
                        val result = account.diagnostic.value
                        if (result?.settings == null || provider !in result.settings.providers) {
                            browserNotice = if (result?.settings == null) result?.notice ?: "Confira a conexão."
                                else "O login com ${provider.label} ainda não foi habilitado no servidor. Use seu convite por e-mail."
                            return@perform
                        }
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
                }
                browserNotice?.let { CardNote(it) }
                TextButton(onClick = { showEmail = !showEmail; password = ""; browserNotice = null },
                    enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Icon(if (showEmail) I.ExpandLess else I.Email, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (showEmail) "Ocultar e-mail e senha" else "Entrar com e-mail e senha")
                }
                if (showEmail) {
                    if (settings?.emailEnabled == false) {
                        CardNote(ACCOUNT_EMAIL_UNAVAILABLE)
                    } else {
                        Label("Use o e-mail e a senha do seu convite.", 13, muted, lines = 2)
                        val fieldShape = RoundedCornerShape(16.dp)
                        OutlinedTextField(email, { email = it.take(254) }, Modifier.fillMaxWidth(), enabled = !busy,
                            label = { Text("E-mail") }, leadingIcon = { Icon(I.AlternateEmail, null) }, singleLine = true,
                            shape = fieldShape, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                        OutlinedTextField(password, { password = it.take(512) }, Modifier.fillMaxWidth(), enabled = !busy,
                            label = { Text("Senha") }, leadingIcon = { Icon(I.Lock, null) }, singleLine = true, shape = fieldShape,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation())
                        val canSubmit = !busy && validAccountEmail(email.trim())
                        fun submit(signUp: Boolean) {
                            val address = email
                            val secret = password
                            password = ""
                            perform { account.authenticate(profileId, address, secret, signUp) }
                        }
                        CardButton("Entrar", Icons.AutoMirrored.Rounded.Login, canSubmit && password.isNotEmpty()) { submit(false) }
                        if (settings?.canSignUp == true) {
                            CardButton("Criar conta", I.PersonAdd, canSubmit && password.length >= 6, outlined = true) { submit(true) }
                        }
                    }
                }
            }
        }
        if (state == null || busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
        state?.notice?.takeIf { browserNotice == null }?.let { CardNote(it) }
        if (showEmail) {
            CardButton("Verificar opções de acesso", I.Tune, !busy, outlined = true) { perform { account.checkSettings() } }
            diagnostic?.let { CardNote(it.notice) }
        }
        if (state != null && state.mode != AccountMode.VISITOR) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
            TextButton(onClick = { perform { account.logout(profileId) } }, enabled = !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = error)) {
                Icon(Icons.AutoMirrored.Rounded.Logout, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Sair desta conta", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun ProviderChoices(enabled: Boolean, onProvider: (AccountProvider) -> Unit) {
    CardButton("Continuar com Google", I.AccountCircle, enabled) { onProvider(AccountProvider.GOOGLE) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for (name in listOf(AccountProvider.MICROSOFT.label, "Apple")) {
            CardButton("$name · Em breve", null, false, Modifier.weight(1f), outlined = true) {}
        }
    }
}
