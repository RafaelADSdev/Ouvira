package app.ouvira

import android.content.Context
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Alignment
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.ouvira.access.Profiles
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable internal fun ParentPinDialog(context: Context, onDismiss: () -> Unit, onSuccess: () -> Unit) {
    val store = remember(context) { FamilyGate.store(context) }
    val profile = remember(context) { Profiles.read(context).active }
    FamilyPinPrompt("Confirmar PIN do responsável", false, onDismiss, { store.verify(profile, it, forEditing = false) }) {
        onSuccess()
    }
}

@Composable internal fun FamilyPinPrompt(
    title: String,
    enroll: Boolean,
    onDismiss: () -> Unit,
    submit: suspend (CharArray) -> FamilyPinResult,
    onAccepted: (FamilyPinResult) -> Unit
) {
    var pin by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var until by remember { mutableLongStateOf(0) }
    var seconds by remember { mutableLongStateOf(0) }
    var working by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val commit = rememberUpdatedState(submit)
    val accepted = rememberUpdatedState(onAccepted)

    LaunchedEffect(until) {
        while (until > 0) {
            seconds = ((until - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
            if (seconds == 0L) break
            delay(250)
        }
    }

    fun send() {
        if (working || seconds > 0 || pin.length < 6 || (enroll && confirmation.length < 6)) return
        if (enroll && pin != confirmation) {
            error = "Os PINs digitados são diferentes."
            confirmation = ""
            return
        }
        val digits = pin.toCharArray()
        pin = ""
        confirmation = ""
        error = null
        working = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = commit.value(digits)
            working = false
            when (result.outcome) {
                FamilyPinOutcome.ACCEPTED -> accepted.value(result)
                FamilyPinOutcome.INCORRECT -> error = "PIN incorreto."
                FamilyPinOutcome.LOCKED -> {
                    seconds = (result.waitMs + 999) / 1000
                    until = SystemClock.elapsedRealtime() + result.waitMs
                }
                FamilyPinOutcome.UNAVAILABLE -> error = "O PIN do responsável está indisponível neste aparelho."
                FamilyPinOutcome.PROFILE_CHANGED -> error = "O perfil ativo mudou. Abra esta tela novamente."
            }
        }
    }

    val fields: @Composable () -> Unit = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (enroll) "Crie um PIN de 6 a 12 números para gerenciar a proteção neste aparelho."
                    else "Digite o PIN do responsável.")
                FamilyPinField(pin, "PIN", !working && seconds == 0L) { pin = it }
                if (enroll) FamilyPinField(confirmation, "Confirmar PIN", !working && seconds == 0L) { confirmation = it }
                val feedback = if (seconds > 0) "Tente novamente em $seconds s." else error
                if (feedback != null) Text(feedback, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
    }
    val confirm: @Composable () -> Unit = {
            TextButton(::send, enabled = !working && seconds == 0L && pin.length >= 6 && (!enroll || confirmation.length >= 6)) {
                Text(if (working) "Verificando…" else if (enroll) "Cadastrar PIN" else "Confirmar")
            }
    }
    val cancel: @Composable () -> Unit = { TextButton(onDismiss, enabled = !working) { Text("Cancelar") } }
    if (isTelevision()) {
        val window = LocalActivity.current?.window ?: return
        DisposableEffect(window) {
            val secure = WindowManager.LayoutParams.FLAG_SECURE
            val wasSecure = window.attributes.flags and secure != 0
            window.addFlags(secure)
            onDispose { if (!wasSecure) window.clearFlags(secure) }
        }
        BackHandler { if (!working) onDismiss() }
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall)
                Box(Modifier.weight(1f, fill = false)) { fields() }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { cancel(); confirm() }
            }
        }
    } else {
        AlertDialog(
            onDismissRequest = { if (!working) onDismiss() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(title) },
            text = fields, confirmButton = confirm, dismissButton = cancel
        )
    }
}

@Composable private fun FamilyPinField(value: String, label: String, enabled: Boolean,
                                       modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(value, { onChange(it.filter { digit -> digit in '0'..'9' }.take(12)) },
        modifier.fillMaxWidth(), enabled = enabled, singleLine = true, label = { Text(label) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done))
}
