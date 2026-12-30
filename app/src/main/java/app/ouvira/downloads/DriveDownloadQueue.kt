package app.ouvira

import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class DownloadFilter(val label:String) {
    ALL("Tudo"), PENDING("Na fila"), PAUSED("Pausados"), FAILED("Falhas");

    fun matches(job:Transfer) = when(this) {
        ALL -> !job.canceled
        PENDING -> job.error.isEmpty()
        PAUSED -> job.paused
        FAILED -> job.failed
    }
}

@Composable internal fun DriveDownloadQueue(vm:LibraryModel) {
    val profile=remember(vm){vm.app.profiles.active.id}
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val library by vm.library.collectAsStateWithLifecycle()
    val progress by vm.app.progress.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf(DownloadFilter.ALL) }
    var cancelIds by remember { mutableStateOf(emptySet<String>()) }
    val visible=remember(jobs,filter){jobs.filter(filter::matches)}
    val summary=remember(jobs,library) {
        val sizes=jobs.mapNotNull { library.byId[it.id]?.bytes?.takeIf { size->size>0 } }
        val count=if(jobs.size==1)"1 arquivo" else "${jobs.size} arquivos"
        val estimate=Formatter.formatFileSize(vm.app,sizes.sum())
        when(sizes.size) {
            0 -> count
            jobs.size -> "$count • $estimate"
            else -> "$count • pelo menos $estimate"
        }
    }
    fun run(command:TransferCommand, ids:Set<String>) {
        vm.task {
            val changed=vm.app.controlTransfers(profile,ids,command)
            if(changed==0 && ids.isNotEmpty())vm.message("Nenhum download alterado. Confira o acesso e a pasta.")
        }
    }
    Column(Modifier.fillMaxSize()) {
        Top("Cópias offline do Drive",vm::back)
        LazyColumn(contentPadding=PaddingValues(bottom=28.dp+LocalPlayerInset.current)) {
            if(jobs.isEmpty()) item {
                Label("Nenhum download pendente",14,muted,modifier=Modifier.padding(20.dp))
            } else {
                item {
                    Label(summary,14,muted,modifier=Modifier.padding(horizontal=20.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal=16.dp),
                        horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        DownloadFilter.entries.forEach { group ->
                            FilterChip(filter==group,{filter=group},{Text(group.label)})
                        }
                    }
                    if(visible.isEmpty())Label("Nenhum arquivo neste filtro",14,muted,modifier=Modifier.padding(20.dp))
                    if(visible.size>1) {
                        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal=10.dp)) {
                            fun batch(command:TransferCommand)=run(command,visible.mapTo(HashSet()){it.id})
                            if(visible.any { it.error.isEmpty() })
                                TextButton({batch(TransferCommand.PAUSE)}){Text("Pausar fila")}
                            if(visible.any { it.paused })
                                TextButton({batch(TransferCommand.RESUME)}){Text("Retomar pausados")}
                            if(visible.any { it.failed })
                                TextButton({batch(TransferCommand.RETRY)}){Text("Repetir falhas")}
                            TextButton({cancelIds=visible.mapTo(HashSet()){it.id}}){Text("Cancelar (${visible.size})")}
                        }
                    }
                }
                items(visible,key={it.id}) { job ->
                    val percent=progress?.takeIf { it.first==job.id && job.error.isEmpty() }?.second
                    val status=when {
                        job.paused || job.failed -> job.error
                        percent==null -> "Aguardando"
                        percent<0 -> "Baixando…"
                        else -> "$percent%"
                    }
                    val command=when {
                        job.paused -> TransferCommand.RESUME
                        job.failed -> TransferCommand.RETRY
                        else -> TransferCommand.PAUSE
                    }
                    val title=library.byId[job.id]?.title ?: "Arquivo"
                    val action=when(command) {
                        TransferCommand.RESUME -> "Retomar"
                        TransferCommand.RETRY -> "Tentar novamente"
                        else -> "Pausar"
                    }
                    ItemRow(when(command) {
                        TransferCommand.RESUME -> I.PlayArrow
                        TransferCommand.RETRY -> I.Refresh
                        else -> I.Pause
                    },title,"$status • $action",tail={
                        Action(I.Close,"Cancelar download de $title"){cancelIds=setOf(job.id)}
                    }) { run(command,setOf(job.id)) }
                    if(percent!=null)DownloadProgress(percent)
                }
            }
        }
    }
    if(cancelIds.isNotEmpty())AlertDialog(onDismissRequest={cancelIds=emptySet()},
        title={Text(if(cancelIds.size==1)"Cancelar download?" else "Cancelar ${cancelIds.size} downloads?")},
        text={Text("Os originais e as cópias prontas serão preservados. Para baixar de novo, faça um pedido manual.")},
        dismissButton={TextButton({cancelIds=emptySet()}){Text("Voltar")}},
        confirmButton={TextButton({run(TransferCommand.CANCEL,cancelIds);cancelIds=emptySet()}){Text("Cancelar download")}})

}

@Composable internal fun DownloadProgress(percent:Int) {
    val modifier=Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=6.dp)
    if(percent in 0..99) LinearProgressIndicator(progress={percent/100f},modifier=modifier)
    else LinearProgressIndicator(modifier)
}
