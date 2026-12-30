package app.ouvira

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.text.format.Formatter
import androidx.core.net.toUri
import androidx.core.content.edit
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun personalTitle(url:URI):String =
    url.path.orEmpty().substringAfterLast('/').substringBeforeLast('.').ifBlank { "Arquivo de áudio" }

internal fun personalFormat(bitrate:Int):String = when {
    bitrate==0 -> "Original"
    bitrate<0 -> "MP4 ${-bitrate}p"
    else -> "MP3 $bitrate kbps"
}

private const val UNPICKED=Int.MIN_VALUE

internal fun folderName(target:String):String =
    target.toUri().lastPathSegment?.substringAfter(':').orEmpty().ifBlank { "Pasta selecionada" }

internal fun personalCommand(state:String):TransferCommand = when(state) {
    "paused" -> TransferCommand.RESUME
    "failed" -> TransferCommand.RETRY
    else -> TransferCommand.PAUSE
}

internal fun personalStatus(state:String, progress:Int, error:String):String {
    if (state == "waiting" && error.isNotBlank()) return error
    val label=when(state) {
        "queued" -> "Na fila"
        "running" -> "Baixando"
        "converting" -> "Convertendo para MP3"
        "checking" -> "Verificando o áudio"
        "waiting" -> "Aguardando"
        "paused" -> "Pausado"
        "failed" -> "Falhou"
        else -> "Aguardando"
    }
    val percent=if(progress in 0..100 && state in listOf("running","converting","paused")) " • $progress%" else ""
    val cause=if(error.isNotBlank() && error!=label) " • $error" else ""
    return label+percent+cause
}

/** Asks once, at the first confirmed download. The queue never depends on the answer. */
@Composable internal fun rememberNotificationAsk():()->Unit {
    val context=LocalContext.current
    val launcher=rememberLauncherForActivityResult(RequestPermission()){}
    return ask@{
        if(Build.VERSION.SDK_INT<33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)return@ask
        val memory=context.getSharedPreferences("personal-downloads",Context.MODE_PRIVATE)
        if(memory.getBoolean("notifications-asked",false))return@ask
        memory.edit { putBoolean("notifications-asked",true) }
        runCatching { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PersonalImport(
    vm: LibraryModel, options: Options, access: MusicSearchAccess, startScan: Boolean,
    askNotifications: () -> Unit, editLink: (() -> Unit)? = null, confirmed: () -> Unit
) {
    val text = vm.linkDraft ?: return
    val catalog = vm.catalogDraft
    val channel = vm.channelDraft?.takeIf { it.access == access }
    val service = remember(text) { musicPage(text) }
    val video = service?.publicYouTubeVideo()?.let { page ->
        vm.videoDraft?.takeIf { it.page == page } ?: YouTubeDraft(page)
    }
    val page = remember(text) { sharedDownloadPage(text) }
    val review = vm.pageReview?.takeIf { it.page == page && it.access == access }
    val offers = review?.options.orEmpty()
    val direct = remember(text) { sharedAudioLink(text) }
    val single = video?.page?.url?.let(::URI) ?: channel?.direct?.file?.url ?: direct
    val isList = offers.size > 1
    var excluded by rememberSaveable(review) { mutableStateOf(emptyList<Int>()) }
    val selected = offers.filterIndexed { index, _ -> index !in excluded }
    val count = if (single == null) selected.size else 1
    var picked by rememberSaveable { mutableIntStateOf(UNPICKED) }
    var saveDefault by rememberSaveable { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val chooseFolder = LocalActions.current.personalTarget
    val mp3Rates by produceState<List<Int>?>(null) { value = withContext(Dispatchers.Default) { availableMp3Rates() } }
    val videoTools = vm.stack.lastOrNull() == "videoDownload"
    val rates = listOf(0) + mp3Rates.orEmpty() + if (videoTools && video != null) VIDEO_FORMATS else emptyList()
    val rate = catalog?.format?.bitrateKbps ?: picked.takeIf { it in rates }
        ?: options.personalBitrate.takeIf { it in rates && picked == UNPICKED } ?: 0
    fun dismiss() { if (!sending) vm.linkDraft = null }
    fun scan() { if (page != null) AudioPageReview(page, access).start(vm) }
    fun enqueue() {
        if (sending || count == 0 || vm.app.downloadAccess() != access || access.isProtected) return
        sending = true
        failure = null
        askNotifications()
        scope.launch {
            var processed = 0
            try {
                val inputs = if (single != null) listOf(single to channel?.direct)
                    else selected.map { it.url to ReviewedAudio(it, access) }
                var message = ""
                for ((url, proof) in inputs) {
                    if (vm.app.downloadAccess() != access) throw SecurityException()
                    message = vm.app.enqueuePersonal(access.profile, url, options.personalTarget, rate,
                        saveDefault && rate >= 0 && processed == 0, catalog, proof, video)
                    processed++
                }
                vm.message(if (inputs.size == 1) message else "${inputs.size} faixas verificadas. Acompanhe em Baixados.")
                if (vm.linkDraft == text && vm.app.downloadAccess() == access) {
                    vm.linkDraft = null
                    confirmed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = if (processed == 0) "Confira o acesso e a pasta antes de tentar de novo."
                    else "$processed faixas verificadas. Confira o acesso e a pasta para continuar."
            } finally { sending = false }
        }
    }
    LaunchedEffect(page, access, startScan) {
        if (startScan && review == null) scan()
    }
    LaunchedEffect(access) {
        if (vm.channelDraft?.access?.let { it != access } == true) dismiss()
        vm.pageReview?.takeIf { it.access != access }?.let { it.cancel(); vm.pageReview = null }
    }

    val colors = MaterialTheme.colorScheme
    val supporting = when {
        isList -> "${offers.size} faixas encontradas · ${page?.host.orEmpty()}"
        catalog != null -> "${catalog.recording.artist} · ${catalog.service.label}"
        channel != null -> "Link do canal · ${single?.host ?: page?.host.orEmpty()}"
        video != null -> "YouTube"
        page != null -> page.host
        else -> single?.host ?: service?.service.orEmpty()
    }
    ModalBottomSheet(onDismissRequest = ::dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.87f).padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label(when {
                        isList -> "Baixar playlist"
                        single != null || offers.isNotEmpty() -> "Baixar música"
                        else -> "Abrir link"
                    }, 24, weight = FontWeight.ExtraBold)
                    Text(supporting, maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                }
                IconButton(::dismiss, enabled = !sending) { Icon(I.Close, "Fechar") }
            }
            if (isList) {
                DownloadQualityMenu(rate, rates, sending) { picked = it }
                Text("Selecione os áudios próprios ou autorizados.", style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp))
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (page != null && offers.isEmpty()) item {
                    when {
                        review == null -> {
                            Text("Consulte a página para ver os arquivos de áudio disponíveis.")
                            TextButton(::scan) { Text("Procurar áudios") }
                        }
                        review.loading -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Procurando áudios…", Modifier.padding(top = 8.dp))
                        }
                        else -> {
                            Text(review.error.orEmpty(), color = colors.error)
                            TextButton(::scan) { Text("Tentar novamente") }
                        }
                    }
                }
                if (isList) {
                    item {
                        val checked = when (selected.size) {
                            offers.size -> ToggleableState.On
                            0 -> ToggleableState.Off
                            else -> ToggleableState.Indeterminate
                        }
                        Row(Modifier.fillMaxWidth().triStateToggleable(checked, enabled = !sending, role = Role.Checkbox) {
                            excluded = if (checked == ToggleableState.On) offers.indices.toList() else emptyList()
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            TriStateCheckbox(checked, null, Modifier.padding(horizontal = 8.dp))
                            Text("Selecionar tudo", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                            Text("$count/${offers.size}", color = colors.onSurfaceVariant)
                        }
                        if (offers.size == MAX_AUDIO_OPTIONS) Text("Mostrando até $MAX_AUDIO_OPTIONS faixas.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    items(offers.size) { index ->
                        val offer = offers[index]
                        val checked = index !in excluded
                        val detail = listOfNotNull(offer.extension.uppercase(), offer.bytes?.let {
                            Formatter.formatShortFileSize(context, it)
                        }, durationLabel(offer.duration).takeIf { offer.duration > 0 }, offer.url.host).joinToString(" · ")
                        Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !sending, role = Role.Checkbox) {
                            excluded = if (it) excluded - index else excluded + index
                        }.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Checkbox(checked, null, Modifier.padding(start = 8.dp))
                            ReviewArtwork()
                            Column(Modifier.weight(1f)) {
                                Text(offer.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                                Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                } else if (count > 0) item {
                    val title = catalog?.recording?.title ?: video?.title?.ifBlank { "Áudio do YouTube" }
                        ?: channel?.direct?.file?.title ?: offers.singleOrNull()?.title ?: single?.let(::personalTitle).orEmpty()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ReviewArtwork()
                        Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!isList && count > 0) item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HorizontalDivider()
                        Label("Qualidade do áudio", 17, weight = FontWeight.Bold)
                        if (catalog != null) Text(catalog.format.label)
                        else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rates.forEach { value ->
                                FilterChip(rate == value, { picked = value }, { Text(personalFormat(value)) }, enabled = !sending)
                            }
                        }
                        when {
                            mp3Rates == null && catalog == null -> Text("Conferindo opções de MP3…")
                            rate < 0 -> Text("O vídeo fica na pasta escolhida e não entra na lista de músicas.")
                            rate > 0 && catalog == null -> Text("A taxa de conversão não aumenta a qualidade da fonte.")
                            rate == 0 -> Text("Mantém o arquivo de áudio da fonte.")
                        }
                        if (rate >= 0) Row(Modifier.fillMaxWidth().toggleable(saveDefault, enabled = !sending,
                            role = Role.Checkbox, onValueChange = { saveDefault = it }).heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Checkbox(saveDefault, null)
                            Text("Usar como padrão")
                        }
                        if (options.personalTarget.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(folderName(options.personalTarget), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            TextButton(chooseFolder, enabled = !sending) { Text("Alterar pasta") }
                        }
                        Text("Baixe somente áudios próprios ou autorizados.", style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                }
                if (video != null) item { RecoverDownloadCover(vm, video, access) }
                if (service != null && video == null && catalog == null) item {
                    Text("Abra este link no serviço de origem.")
                    TextButton(onClick = {
                        if (vm.app.downloadAccess() == access && !access.isProtected) {
                            runCatching {
                                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                    service.url.toUri()))
                            }.onFailure { vm.message("Não foi possível abrir o serviço neste aparelho.") }
                        }
                    }) { Text("Abrir no serviço") }
                }
            }
            if (sending) LinearProgressIndicator(Modifier.fillMaxWidth())
            failure?.let { Text(it, color = colors.error) }
            if (isList && options.personalTarget.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(folderName(options.personalTarget), Modifier.weight(1f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    TextButton(chooseFolder, enabled = !sending) { Text("Alterar pasta") }
                }
            }
            if (single != null || offers.isNotEmpty()) Button(
                onClick = if (options.personalTarget.isBlank()) chooseFolder else ::enqueue,
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), enabled = count > 0 && !sending
            ) {
                Icon(I.Download, null)
                Spacer(Modifier.width(8.dp))
                Text(when {
                    options.personalTarget.isBlank() -> "Escolher pasta"
                    isList -> "Baixar ($count)"
                    else -> "Baixar"
                })
            }
            Row(Modifier.align(Alignment.CenterHorizontally)) {
                TextButton(::dismiss, enabled = !sending) { Text("Cancelar") }
                if (editLink != null && page != null) TextButton(editLink, enabled = !sending) { Text("Editar link") }
            }
        }
    }
}

@Composable internal fun DownloadQualityMenu(rate: Int, rates: List<Int>, busy: Boolean, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(top = 8.dp)) {
        OutlinedButton({ open = true }, enabled = !busy) {
            Icon(I.Headphones, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Qualidade · ${personalFormat(rate)}")
            Icon(I.ArrowDropDown, null)
        }
        DropdownMenu(open, { open = false }) {
            rates.forEach { value ->
                DropdownMenuItem(text = { Text(personalFormat(value)) }, onClick = {
                    select(value)
                    open = false
                }, trailingIcon = { if (rate == value) Icon(I.Check, "Selecionado") })
            }
        }
    }
}

@Composable private fun ReviewArtwork() {
    Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center) {
        Icon(I.MusicNote, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable private fun RecoverDownloadCover(vm: LibraryModel, video: YouTubeDraft, access: MusicSearchAccess) {
    val scope = rememberCoroutineScope()
    var missing by remember(video, access) { mutableStateOf(false) }
    var repairing by remember(video, access) { mutableStateOf(false) }
    LaunchedEffect(video, access) {
        if (vm.app.downloadAccess() == access) missing = vm.app.profiles.active.missingVideoCovers(video.page).isNotEmpty()
    }
    if (missing) TextButton(enabled = !repairing, onClick = {
        repairing = true
        scope.launch {
            try {
                if (vm.app.repairVideoCovers(video.page, access)) {
                    vm.linkDraft = null
                    vm.message("Capa atualizada na biblioteca.")
                } else vm.message("Capa indisponível. Confira a conexão e tente novamente.")
            } catch (_: java.io.IOException) {
                vm.message("Não foi possível salvar a capa.")
            } finally { repairing = false }
        }
    }) { Text(if (repairing) "Buscando capa…" else "Recuperar capa") }
}

internal fun LazyListScope.personalQueue(jobs:List<PersonalDownload>,
    run:(TransferCommand,String)->Unit, cancel:(PersonalDownload)->Unit) {
    item(key="personal-header") {
        Label("Novos downloads",19,weight=FontWeight.Bold,modifier=Modifier.padding(start=20.dp,top=16.dp))
        if(jobs.isEmpty())Label("Nenhum novo download em andamento",14,muted,modifier=Modifier.padding(20.dp))
    }
    items(jobs,key={"personal-"+it.id}) { job ->
        val command=personalCommand(job.state)
        val action=when(command) {
            TransferCommand.RESUME -> "Continuar"
            TransferCommand.RETRY -> "Tentar novamente"
            else -> "Pausar"
        }
        ItemRow(when(command) {
            TransferCommand.RESUME -> I.PlayArrow
            TransferCommand.RETRY -> I.Refresh
            else -> I.Pause
        },job.title,personalStatus(job.state,job.progress,job.error)+"\n"+
            personalFormat(job.bitrate)+" • "+folderName(job.target)+" • "+action,tail={
            Action(I.Close,"Cancelar download de ${job.title}"){cancel(job)}
        }) { run(command,job.id) }
        if(job.state in listOf("running","converting","checking"))DownloadProgress(job.progress)
    }
}
