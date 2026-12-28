package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun SoundScreen(vm:LibraryModel) {
    val owner=remember(vm){vm.app.profiles.active}
    val store=owner.sound
    val current by store.state.collectAsStateWithLifecycle()
    val selected=current
    val general by owner.options.collectAsStateWithLifecycle()
    val tags by owner.playback.levelTags.collectAsStateWithLifecycle()
    val active by owner.playback.playing.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SoundSelection?>(null) }
    val focus=remember { FocusRequester() }
    val tv=isTelevision()
    LaunchedEffect(tv){ if(tv) focus.requestFocus() }
    Column {
        Top("Áudio e filas",vm::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom=LocalPlayerInset.current+24.dp)) {
            Column(Modifier.padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Label("Ajuste de som",18,weight=FontWeight.Bold)
                Box {
                    OutlinedButton({expanded=true},Modifier.fillMaxWidth().focusRequester(focus).smartListFocus()) {
                        Text(selected.manual?.label ?: "Automático",Modifier.weight(1f))
                        Icon(I.KeyboardArrowDown,null)
                    }
                    DropdownMenu(expanded,{expanded=false}) {
                        (listOf<SoundOutput?>(null)+manualSounds).forEach { choice->
                            DropdownMenuItem(text={Text(choice?.label ?: "Automático")},onClick={
                                expanded=false
                                if(owner===vm.app.profiles.active)store.select(choice,general)
                            },trailingIcon={if(selected.manual==choice) Icon(I.Check,null)})
                        }
                    }
                }
                val route=selected.device
                val note=when {
                    selected.manual!=null -> "Este ajuste fica ativo até você voltar ao automático. A saída do sistema não muda."
                    route==null -> "Toque uma música para identificar a saída. Se o Android não distinguir seus aparelhos, escolha um ajuste manual."
                    active -> "Saída em uso • ${route.label}"
                    else -> "Última saída detectada • ${route.label}"
                }
                Label(note,14,muted,lines=4)
            }
            if(selected.manual==null && selected.device!=null) {
                ItemRow(I.Speaker,"Ajustes próprios desta saída",
                    if(selected.tuning==null)"Usando as preferências gerais do perfil." else "Ativados ao reconhecer este aparelho.",
                    tail={Switch(selected.tuning!=null,null)}) {
                    if(selected.tuning!=null)deleting=selected
                    else store.separate(selected,general,true)
                }
            }
            ItemRow(I.Tune,"Equalizador",selected.options(general).eqPreset.label){vm.show("eq")}
            HorizontalDivider(Modifier.padding(horizontal=20.dp))
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Label("Volume uniforme",18,weight=FontWeight.Bold)
                Label("Reduz o volume de gravações mais altas usando as informações da música. O modo álbum preserva a diferença de volume entre faixas quando há dados do álbum.",14,muted,lines=6)
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    LevelMode.entries.forEach { mode->
                        val label=when(mode) {
                            LevelMode.OFF -> "Desligado"
                            LevelMode.TRACK -> "Por faixa"
                            LevelMode.ALBUM -> "Por álbum"
                        }
                        FilterChip(selected.mode==mode,{store.leveling(selected,mode)},label={Text(label)},
                            modifier=Modifier.smartListFocus())
                    }
                }
                if(selected.mode!=LevelMode.OFF) Label(
                    if(active) tags.summary(selected.mode) else "Durante a reprodução, confira aqui o ajuste aplicado. Sem dados de volume, o som permanece igual.",
                    14,lilac,lines=5)
            }
            HorizontalDivider(Modifier.padding(horizontal=20.dp))
            ItemRow(I.QueueMusic,"Minhas filas","Crie filas independentes e retome cada uma de onde parou.",true){
                vm.go("multiQueue")
            }
        }
    }
    deleting?.let { captured->
        AlertDialog(onDismissRequest={deleting=null},title={Text("Usar os ajustes gerais?")},
            text={Text("Os ajustes salvos para ${captured.device?.label} serão removidos deste perfil.")},
            dismissButton={TextButton({deleting=null}){Text("Cancelar")}},
            confirmButton={TextButton({store.separate(captured,general,false);deleting=null}){Text("Usar gerais")}})
    }
}
