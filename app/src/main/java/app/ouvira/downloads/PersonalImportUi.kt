package app.ouvira

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.text.format.Formatter
import androidx.core.net.toUri
import androidx.core.content.edit
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.net.URI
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

@Composable internal fun PersonalImport(vm:LibraryModel, options:Options, restricted:Boolean, revision:Long, confirmed:()->Unit) {
    val text=vm.linkDraft ?: return
    val owner=remember(vm){vm.app.profiles.active.id}
    val access=MusicSearchAccess(owner,revision,restricted)
    val catalog=vm.catalogDraft
    val channel=vm.channelDraft
    if(channel!=null && channel.access!=access) {
        LaunchedEffect(channel) { if(vm.channelDraft===channel) vm.linkDraft=null }
        return
    }
    val service=remember(text){musicPage(text)}
    val page=remember(text){sharedDownloadPage(text)}
    val review=vm.pageReview?.takeIf { it.page==page && it.access==access }
    val selected=review?.selected ?: channel?.direct
    val video=service?.publicYouTubeVideo()?.let { page ->
        vm.videoDraft?.takeIf { it.page==page } ?: YouTubeDraft(page)
    }
    val url=video?.page?.url?.let(::URI) ?: selected?.file?.url ?: remember(text){sharedAudioLink(text)}
    LaunchedEffect(access) {
        vm.pageReview?.takeIf { it.access!=access }?.let {
            it.cancel()
            vm.pageReview=null
        }
    }
    val chooseFolder=LocalActions.current.personalTarget
    // UNPICKED follows the saved preference until the person picks a format for this request.
    var picked by rememberSaveable { mutableIntStateOf(UNPICKED) }
    var saveDefault by rememberSaveable { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    val mp3Rates by produceState<List<Int>?>(null) {
        value=withContext(Dispatchers.Default) { availableMp3Rates() }
    }
    val rates=listOf(0)+mp3Rates.orEmpty()+if(video!=null) VIDEO_FORMATS else emptyList()
    val wanted=if(picked==UNPICKED)options.personalBitrate else picked
    val bitrate=catalog?.format?.bitrateKbps ?: wanted.takeIf { it in rates }
    BackHandler {
        if(review?.selected!=null && review.options.size>1) review.select(null) else vm.linkDraft=null
    }
    Column(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Label(if(catalog==null)"Importar áudio por link" else "Baixar música",18)
        if(restricted) {
            Text("Downloads por link não estão disponíveis em perfis protegidos.")
            TextButton(onClick={vm.linkDraft=null},modifier=Modifier.align(Alignment.End)){Text("Cancelar")}
            return@Column
        }
        if(channel!=null) {
            Text("Link publicado pelo canal no YouTube",fontWeight=FontWeight.Bold)
            Text("Baixe apenas arquivos próprios ou autorizados de até 200 MiB.")
        } else if(catalog==null && review==null && vm.videoDraft==null) {
            Text("Cole o link HTTPS de uma página, feed ou arquivo. Baixe apenas áudios próprios ou autorizados de até 200 MiB.")
            OutlinedTextField(text,{vm.linkDraft=it.take(4096)},modifier=Modifier.fillMaxWidth(),enabled=!sending,
                label={Text("Link da página ou do arquivo")},maxLines=3,
                isError=text.isNotBlank() && url==null && service==null && page==null)
        } else if(catalog!=null) {
            Text(catalog.recording.title, fontWeight=FontWeight.Bold)
            Text(catalog.recording.artist+" • "+catalog.service.label)
            Text(catalog.format.label)
        }
        if(video!=null) {
            Text(video.title.ifBlank { "Vídeo do YouTube" },fontWeight=FontWeight.Bold)
            Text("YouTube • Baixe apenas conteúdo próprio ou autorizado.")
            key(video.page, access) {
                val scope = rememberCoroutineScope()
                var missing by remember { mutableStateOf(false) }
                var repairing by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    val profile = vm.app.profiles.active
                    if (profile.id == owner && vm.app.downloadAccess() == access)
                        missing = profile.missingVideoCovers(video.page).isNotEmpty()
                }
                if (missing) {
                    Text("Esta música já está na biblioteca. Você pode buscar só a capa do vídeo.")
                    OutlinedButton(enabled = !sending && !repairing, onClick = {
                        repairing = true
                        scope.launch {
                            try {
                                val restored = vm.app.repairVideoCovers(video.page, access)
                                if (restored) vm.linkDraft = null
                                vm.message(if (restored) "Capa atualizada na biblioteca." else "Capa indisponível. Confira a conexão e tente novamente.")
                            } catch (_: java.io.IOException) {
                                vm.message("Não foi possível salvar a capa.")
                            } finally { repairing = false }
                        }
                    }) { Text(if (repairing) "Buscando capa…" else "Recuperar capa") }
                }
            }
            TextButton(enabled=!sending,onClick={
                vm.sharedMusicPage=service
                vm.linkDraft=null
                vm.go("discover")
            }){Text("Ver links do canal")}
        } else if(service!=null) {
            val kind = service.catalogLink()?.kind?.label ?: "Link"
            Text("$kind • ${service.service}")
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                TextButton(onClick={vm.linkDraft=null}){Text("Cancelar")}
                TextButton(onClick={
                    vm.sharedMusicPage=service
                    vm.linkDraft=null
                    vm.go("discover")
                }){Text("Ver na busca")}
            }
            return@Column
        }
        if(page!=null) {
            PageOptions(page,review,sending,
                analyze={AudioPageReview(page,access).start(vm)},
                edit={vm.linkDraft=text},cancel={vm.linkDraft=null})
            if(selected==null) return@Column
        } else if(url!=null && catalog==null && video==null) {
            Text("Origem • Link direto de "+url.host)
            Text("Título • "+personalTitle(url))
        }
        Text("Pasta dos novos downloads • "+
            if(options.personalTarget.isBlank())"ainda não escolhida" else folderName(options.personalTarget))
        if(options.personalTarget.isNotBlank())TextButton(onClick=chooseFolder){Text("Alterar pasta")}
        if(catalog==null) {
            Label("Formato",15)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                rates.forEach { rate -> FilterChip(bitrate==rate,{picked=rate},{Text(personalFormat(rate))}) }
            }
        }
        if(mp3Rates==null && catalog==null) Text("Conferindo as opções de MP3…")
        else if(bitrate==null)Text("O formato padrão não está disponível. Escolha outro.")
        else if(bitrate>0 && catalog==null)Text("Converta somente se tiver autorização. O MP3 precisa de espaço extra. "+
            "Uma taxa maior não recupera detalhes perdidos na origem.")
        else if(bitrate<0)Text("O vídeo fica na pasta escolhida e não entra na lista de músicas. "+
            "Se não houver essa resolução, o Ouvira baixa a mais próxima.")
        // A video quality is a choice for one download. Audio stays the default for everything else.
        if(bitrate==null || bitrate>=0) Row(Modifier.fillMaxWidth().toggleable(saveDefault,role=Role.Checkbox,onValueChange={saveDefault=it}),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Checkbox(saveDefault,null)
            Text("Usar como padrão")
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
            TextButton(onClick={vm.linkDraft=null}){Text("Cancelar")}
            if(options.personalTarget.isBlank())TextButton(onClick=chooseFolder){Text("Escolher pasta")}
            else TextButton(enabled=url!=null && bitrate!=null && !sending,onClick={
                val source=url ?: return@TextButton
                val rate=bitrate ?: return@TextButton
                val target=options.personalTarget
                val keep=saveDefault && rate>=0
                if(vm.app.profiles.active.id!=owner || FamilyGate.isProtected(vm.app,owner))return@TextButton
                sending=true
                confirmed()
                vm.task {
                    try {
                        vm.message(vm.app.enqueuePersonal(owner,source,target,rate,keep,catalog,selected,video))
                        if(vm.linkDraft==text && vm.pageReview===review) {
                            if(review!=null && review.options.size>1) review.select(null)
                            else vm.linkDraft=null
                        }
                    } finally { sending=false }
                }
            }){Text("Baixar")}
        }
    }
}

@Composable private fun PageOptions(
    page:URI, review:AudioPageReview?, sending:Boolean, analyze:()->Unit, edit:()->Unit, cancel:()->Unit
) {
    val chosen=review?.selected?.file
    val context=LocalContext.current
    fun details(item:OfferedAudio) = item.extension.uppercase() +
        (item.bytes?.let { " • "+Formatter.formatShortFileSize(context,it) } ?: "")+" • "+item.url.host
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text("Página • "+page.host,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
        if(review!=null)TextButton(onClick=edit,enabled=!sending){Text("Editar link")}
    }
    when {
        review==null -> Text("O Ouvira vai consultar a página. Você escolhe o áudio antes de baixar.")
        review.loading -> {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Procurando áudios para baixar…")
        }
        review.error!=null -> Text(review.error.orEmpty())
        chosen!=null -> {
            Surface(Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.large,color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(chosen.title,fontWeight=FontWeight.Bold)
                    Text(details(chosen),style=MaterialTheme.typography.bodyMedium)
                    if(review.options.size>1)TextButton(onClick={review.select(null)},enabled=!sending) {
                        Text("Escolher outro áudio")
                    }
                }
            }
        }
        else -> {
            var filter by remember(review){mutableStateOf("")}
            val options=review.options
            val matches=remember(filter,options) {
                val needle=filter.trim().folded()
                options.filter { needle in it.title.folded() || needle in it.extension }
            }
            Label(if(options.size==MAX_AUDIO_OPTIONS)"Escolha entre os primeiros $MAX_AUDIO_OPTIONS áudios"
                else "Escolha um áudio • ${options.size} encontrados",16)
            if(options.size>5) OutlinedTextField(filter,{filter=it.take(100)},singleLine=true,
                label={Text("Filtrar por título ou formato")},modifier=Modifier.fillMaxWidth())
            if(matches.isEmpty()) Text("Nenhum áudio com esse filtro.")
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=260.dp)) {
                items(matches) { file ->
                    ItemRow(I.MusicNote,file.title,details(file)){review.select(file)}
                }
            }
        }
    }
    if(chosen==null) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
        TextButton(onClick=cancel){Text("Cancelar")}
        if(review==null || review.error!=null) Button(onClick=analyze) {
            Text(if(review==null)"Procurar áudios" else "Tentar novamente")
        }
    }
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
