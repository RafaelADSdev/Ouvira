package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun YouTubeLinksDialog(
    video: MusicPage,
    title: String,
    web: YouTubePages,
    dismiss: () -> Unit,
    openVideo: () -> Unit,
    download: (String) -> Unit,
    choose: (ChannelLink) -> Unit,
) = key(video, web) {
    var attempt by remember { mutableIntStateOf(0) }
    var links by remember { mutableStateOf<ChannelLinks?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val loading = attempt > 0 && links == null && error == null
    LaunchedEffect(attempt) {
        if (attempt == 0) return@LaunchedEffect
        try {
            links = web.downloads(video)
        } catch (e: CatalogIssue) {
            error = e.explanation
        }
    }
    AlertDialog(
        modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 460.dp).fillMaxWidth(),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        onDismissRequest = dismiss,
        title = { Text("Vídeo do YouTube") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    links?.title?.ifBlank { title } ?: title,
                    style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis
                )
                Button(modifier = Modifier.fillMaxWidth(), onClick = { download(links?.title.orEmpty()) }) {
                    Text("Baixar áudio ou vídeo")
                }
                val result = links
                when {
                    loading -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Conferindo a descrição no YouTube…")
                    }
                    error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                    result == null -> Text("Escolha a pasta e o formato na próxima tela. " +
                        "Você também pode procurar um arquivo que o canal tenha publicado na descrição.")
                    result.files.isEmpty() -> Text("Não encontramos um link de download de áudio na descrição deste vídeo.")
                    else -> {
                        Text("Escolha um link para revisar na Central de Downloads. O arquivo vem do site indicado pelo canal.")
                        result.files.forEach { item ->
                            OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { choose(item) }) {
                                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                    Text(item.url.host, style = MaterialTheme.typography.titleSmall)
                                    Text(item.label, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                TextButton(onClick = openVideo) { Text("Abrir no YouTube") }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Fechar") } },
        confirmButton = {
            if (links == null && !loading) {
                TextButton(onClick = { error = null; attempt++ }) {
                    Text(if (error == null) "Procurar links" else "Tentar novamente")
                }
            }
        }
    )
}
