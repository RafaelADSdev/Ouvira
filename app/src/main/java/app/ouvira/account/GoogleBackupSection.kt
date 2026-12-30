package app.ouvira

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.layout.*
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

    Text("Backup no Google Drive", style = MaterialTheme.typography.titleMedium)
    Text("Guarde a biblioteca e as configurações deste perfil, mesmo como visitante. O backup é manual e separado do login na Conta Ouvira.",
        style = MaterialTheme.typography.bodyMedium, color = muted)
    val session = connection
    if (session == null) {
        Button(onClick = { runAction {
            val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(BACKUP_SCOPE))).build()
            val result = Identity.getAuthorizationClient(context).authorize(request).await()
            checkActive()
            if (result.hasResolution()) {
                launcher.launch(IntentSenderRequest.Builder(requireNotNull(result.pendingIntent)).build())
                authorizing = true
            } else connect(result.accessToken)
        } }, enabled = !busy && !authorizing, modifier = Modifier.fillMaxWidth()) {
            Text("Conectar Google Drive")
        }
    } else {
        Text(session.email, style = MaterialTheme.typography.bodyMedium)
        Button(onClick = { includeHistory = false; destination = true }, enabled = !busy,
            modifier = Modifier.fillMaxWidth()) { Text("Salvar backup") }
        OutlinedButton(onClick = { runAction {
            choices = withContext(Dispatchers.IO) { session.drive.list() }
            if (choices.isEmpty()) notice = "Nenhum backup do Ouvira nesta conta Google."
        } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Restaurar backup") }
        TextButton(onClick = { connection = null; notice = null }, enabled = !busy) { Text("Encerrar acesso nesta tela") }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    notice?.let { Text(it, color = muted) }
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
private fun BackupCheck(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
