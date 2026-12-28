package app.ouvira

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun MusicServicesScreen(vm: LibraryModel, initialQuery: String, onBack: () -> Unit) {
    val app = vm.app
    val context = LocalContext.current
    val owner = remember(app) { app.profiles.active }
    val familyRevision = remember(app) { FamilyGate.revision(app) }
    val revision by familyRevision.collectAsStateWithLifecycle()
    val isProtected = FamilyGate.isProtected(app, owner.id)
    val canSearch = app.profiles.active === owner && !isProtected

    fun currentAccess(): MusicSearchAccess? {
        if (app.profiles.active !== owner) return null
        return MusicSearchAccess(owner.id, familyRevision.value, FamilyGate.isProtected(app, owner.id))
    }

    // Keep both the draft and the approval out of saved instance state.
    var draft by remember(initialQuery, canSearch) {
        mutableStateOf(if (canSearch) musicSearchTerms(initialQuery).orEmpty() else "")
    }
    var review by remember(initialQuery, canSearch, revision) { mutableStateOf<MusicSearchReview?>(null) }

    Column(Modifier.fillMaxSize()) {
        Top("Serviços musicais", onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp + LocalPlayerInset.current),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (canSearch) {
                val valid = remember(draft) { musicSearchTerms(draft) != null }
                val invalid = draft.isNotEmpty() && !valid
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Título, artista ou álbum") },
                    singleLine = true,
                    isError = invalid,
                    supportingText = {
                        Text(when {
                            draft.length > MUSIC_SEARCH_LIMIT -> "Use até $MUSIC_SEARCH_LIMIT caracteres."
                            invalid -> "Use apenas termos musicais. Remova links, arquivos, caminhos e dados privados."
                            else -> "Escolha um serviço para revisar o texto que será enviado."
                        })
                    },
                )

                for (service in MusicSearchService.entries) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = valid,
                        onClick = { review = MusicSearchReview.prepare(service, draft, currentAccess()) },
                    ) { Text(service.label) }
                }

                TextButton(onClick = {
                    if (currentAccess()?.isProtected == false) vm.go("imports")
                }) { Text("Importar arquivo de playlist") }
            } else {
                Text("A busca em serviços externos está indisponível neste perfil.")
            }
            TextButton(onClick = {
                if (app.profiles.active === owner) vm.go("discover")
            }) { Text("Buscar na biblioteca") }
        }
    }

    if (canSearch) review?.let { pending ->
        fun cancel() {
            pending.cancel()
            review = null
        }

        AlertDialog(
            onDismissRequest = ::cancel,
            title = { Text("Revisar busca") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Destino: ${pending.service.label} (${pending.service.host})")
                    Text("Termos enviados", style = MaterialTheme.typography.labelLarge)
                    Text(pending.terms, style = MaterialTheme.typography.bodyLarge)
                    Text("O link abre no aplicativo ou navegador. O serviço pode registrar a busca.")
                }
            },
            dismissButton = { TextButton(onClick = ::cancel) { Text("Editar termos") } },
            confirmButton = {
                TextButton(onClick = {
                    review = null
                    val confirmed = pending.confirm(currentAccess()) { url ->
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE),
                            )
                        }.onFailure { vm.message("Não foi possível abrir o serviço neste aparelho.") }
                    }
                    if (!confirmed) vm.message("O acesso ao perfil mudou. Revise a busca novamente.")
                }) { Text("Abrir no serviço") }
            },
        )
    }
}
