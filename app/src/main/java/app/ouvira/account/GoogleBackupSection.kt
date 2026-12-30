package app.ouvira

import androidx.compose.material.icons.rounded.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private class DriveConnection(val drive: GoogleBackupDrive, val email: String)
private class RestoreChoice(val data: ProfileBackup, val preview: LibraryBackupPreview)

@Composable
internal fun GoogleBackupSection(app: Ouvira, profile: ProfileLibrary) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(profile) { LibraryBackupStore(app, profile) }
    var connection by remember { mutableStateOf<DriveConnection?>(null) }
    var busy by remember { mutableStateOf(false) }
    var authorizing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var includeHistory by remember { mutableStateOf(false) }
    var applySettings by remember { mutableStateOf(true) }
    var choices by remember { mutableStateOf(emptyList<BackupFile>()) }
    var destination by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf<RestoreChoice?>(null) }

    fun checkActive() {
        check(profile === app.profiles.active && !FamilyGate.isProtected(app, profile.id))
    }

    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                checkActive()
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: LibraryBackupException) {
                notice = e.message
            } catch (_: Exception) {
                notice = "Não foi possível concluir. Confira a conta Google, a conexão e a permissão do Drive."
            } finally {
                busy = false
            }
        }
    }

    suspend fun connect(token: String?) {
        val drive = GoogleBackupDrive(requireNotNull(token))
        val email = withContext(Dispatchers.IO) { drive.account() }
        checkActive()
        connection = DriveConnection(drive, email)
    }

    val launcher = rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
        if (!authorizing) return@rememberLauncherForActivityResult
        authorizing = false
        if (result.resultCode == android.app.Activity.RESULT_CANCELED) {
            notice = "Autorização cancelada."
        } else runAction {
            connect(driveAuthorization(result) {
                Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(it)
            }.accessToken)
        }
    }

    val session = connection
    AccountCard {
        CardHeader(I.Backup, "Backup no Google Drive", "Biblioteca e configurações deste perfil, mesmo como visitante") {
            if (session != null) StatusPill("Conectado", AccountOk)
        }
        if (session == null) {
            Label("O backup é manual e fica na sua própria conta Google, separado do login na Conta Ouvira.", 14, muted, lines = 4)
            CardButton("Conectar Google Drive", I.AddToDrive, !busy && !authorizing) { runAction {
                val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(BACKUP_SCOPE))).build()
                val result = Identity.getAuthorizationClient(context).authorize(request).await()
                checkActive()
                if (result.hasResolution()) {
                    launcher.launch(IntentSenderRequest.Builder(requireNotNull(result.pendingIntent)).build())
                    authorizing = true
                } else connect(result.accessToken)
            } }
        } else {
            DriveAccountRow(session.email, !busy) { connection = null; notice = null }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CardButton("Salvar", I.CloudUpload, !busy, Modifier.weight(1f)) { includeHistory = false; destination = true }
                CardButton("Restaurar", I.Restore, !busy, Modifier.weight(1f), outlined = true) { runAction {
                    choices = withContext(Dispatchers.IO) { session.drive.list() }
                    if (choices.isEmpty()) notice = "Nenhum backup do Ouvira nesta conta Google."
                } }
            }
            Label("Cada backup cria uma nova cópia privada. As anteriores são mantidas.", 12, muted, lines = 3)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
        notice?.let { CardNote(it) }
    }
    if (session == null) return

    if (choices.isNotEmpty()) {
        val format = DateTimeFormatter.ofPattern("dd/MM/yyyy 'às' HH:mm:ss", ptBR).withZone(ZoneId.systemDefault())
        AlertDialog(onDismissRequest = { choices = emptyList() }, title = { Text("Escolha um backup") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Até 25 cópias mais recentes de ${session.email}.")
                for (file in choices) TextButton(onClick = {
                    choices = emptyList()
                    runAction {
                        val data = withContext(Dispatchers.IO) { session.drive.download(file) }
                        checkActive()
                        includeHistory = false
                        applySettings = true
                        restore = RestoreChoice(data, store.preview(data.library))
                    }
                }) { Text(format.format(file.created)) }
            } }, confirmButton = { TextButton({ choices = emptyList() }) { Text("Cancelar") } })
    }

    val choice = restore
    if (!destination && choice == null) return
    fun dismiss() { destination = false; restore = null }
    AlertDialog(onDismissRequest = ::dismiss,
        title = { Text(if (choice == null) "Salvar no Drive?" else "Revisar restauração") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(session.email)
            if (choice == null) {
                Text("Uma nova cópia privada incluirá títulos, artistas, favoritas, edições, playlists, sessões e preferências de tela, áudio, DJ e Android Auto.")
                Text("Filas compatíveis voltam como sessões. Filas exclusivas do Modo Viagem ficam no aparelho.")
                Text("Não inclui músicas, capas, senhas, PIN nem pastas. As cópias anteriores serão mantidas.")
            } else {
                val plan = choice.preview.plan
                Text("${plan.matches.count { it.songId != null }} de ${plan.matches.size} faixas identificadas. " +
                    "${plan.favorites.size} favoritas, ${plan.edits.size} edições, ${plan.playlists.size} playlists e ${plan.sessions.size} sessões para adicionar.")
                Text("${plan.incompletePlaylists + plan.incompleteSessions} listas ou sessões incompletas e ${plan.editConflicts} edições em conflito serão ignoradas. A fila atual será mantida.")
                if (plan.matches.any { it.songId == null }) Text("Adicione as músicas ausentes à biblioteca e restaure novamente para completar as listas.")
                BackupCheck("Aplicar configurações de tela, áudio, DJ e Android Auto", applySettings) { applySettings = it }
            }
            if ((choice == null || choice.data.history != null) && profile.privacy.enabled)
                BackupCheck("Incluir histórico e tempos de escuta", includeHistory) { includeHistory = it }
        } },
        dismissButton = { TextButton(::dismiss) { Text("Cancelar") } },
        confirmButton = { Button(onClick = {
            val history = includeHistory
            val settings = applySettings
            val generation = profile.privacy.generation
            dismiss()
            runAction {
                if (choice == null) {
                    val backup = store.googleBackup(history)
                    withContext(Dispatchers.IO) {
                        val bytes = backup.encode()
                        ensureActive()
                        checkActive()
                        if (history) check(profile.privacy.enabled && profile.privacy.generation == generation)
                        session.drive.upload(bytes)
                    }
                    notice = if (backup.omitted == 0) "Backup salvo no Google Drive."
                        else "Backup salvo. ${backup.omitted} listas ou sessões incompletas ficaram de fora."
                } else {
                    val result = if (history && choice.data.history != null) {
                        profile.privacy.mergeBackup(generation) { store.restore(choice.preview, choice.data.history) }
                    } else store.restore(choice.preview)
                    if (result is LibraryBackupRestore.ReviewAgain) {
                        restore = RestoreChoice(choice.data, result.preview)
                        notice = "A biblioteca mudou. Revise as novas correspondências."
                    } else {
                        checkActive()
                        if (settings) {
                            try {
                                withContext(Dispatchers.IO) {
                                    app.editOptions(profile.prefix) { current ->
                                        checkActive()
                                        portableOptions(choice.data.options, current)
                                    }
                                    profile.sound.restoreSound(choice.data.sound)
                                    choice.data.dj.merge(DjPreferences(app, profile), choice.preview.plan.matches)
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) {
                                notice = "Biblioteca restaurada. Confira as configurações, pois a aplicação foi interrompida."
                                return@runAction
                            }
                        }
                        notice = "Restauração concluída neste perfil."
                    }
                }
            }
        }) { Text(if (choice == null) "Salvar" else "Restaurar") } })
}

@Composable
private fun DriveAccountRow(email: String, enabled: Boolean, disconnect: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(38.dp).background(lilac, CircleShape), contentAlignment = Alignment.Center) {
            Label(email.firstOrNull()?.uppercase() ?: "G", 16, MaterialTheme.colorScheme.onPrimary, FontWeight.ExtraBold)
        }
        Column(Modifier.weight(1f)) {
            Label(email, 14, weight = FontWeight.SemiBold)
            Label("Conta Google em uso nesta tela", 12, muted)
        }
        TextButton(onClick = disconnect, enabled = enabled) { Text("Desconectar") }
    }
}

@Composable
private fun BackupCheck(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
