package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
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


@Composable internal fun SoundScreen(vm:LibraryModel) {
    val owner=remember(vm){vm.app.profiles.active}
    val store=owner.sound
    val selected by store.state.collectAsStateWithLifecycle()
    val general by owner.options.collectAsStateWithLifecycle()
    val tags by owner.playback.levelTags.collectAsStateWithLifecycle()
    val active by owner.playback.playing.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    var volumeMenu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SoundSelection?>(null) }
    val focus=remember { FocusRequester() }
    val tv=isTelevision()
    LaunchedEffect(tv){ if(tv) focus.requestFocus() }
    Column {
        Top("Áudio e filas",vm::back)
        Column(
            Modifier.weight(1f).padding(bottom = LocalPlayerInset.current)
                .verticalScroll(rememberScrollState()).padding(bottom = 20.dp)
        ) {
            val route = selected.device
            val output = route?.label?.let {
                if (it.startsWith("Alto-falante • ")) "Alto-falante" else it
            }
            val note = when {
                selected.manual != null -> "Ajuste manual até voltar ao automático. A saída de áudio não muda."
                output == null -> "Reproduza uma música para detectar a saída."
                active -> "Em uso · $output"
                else -> "Última saída · $output"
            }
            Surface(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column {
                    Box {
                        Row(
                            Modifier.fillMaxWidth().focusRequester(focus).smartListFocus()
                                .clickable { expanded = true }.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(I.Speaker, null, tint = lilac)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Label("Ajuste de som", 13, lilac, FontWeight.Bold)
                                Label(selected.manual?.label ?: "Automático", 19, ink, FontWeight.Bold, lines = 2)
                                Label(note, 13, muted, lines = 5)
                            }
                            Icon(I.KeyboardArrowDown, null, tint = muted)
                        }
                        DropdownMenu(expanded, { expanded = false }) {
                            (listOf<SoundOutput?>(null) + manualSounds).forEach { choice ->
                                DropdownMenuItem(
                                    text = { Label(choice?.label ?: "Automático") },
                                    onClick = {
                                        expanded = false
                                        if (owner === vm.app.profiles.active) store.select(choice, general)
                                    },
                                    trailingIcon = { if (selected.manual == choice) Icon(I.Check, null, tint = lilac) }
                                )
                            }
                        }
                    }
                    if (selected.manual == null && route != null) {
                        val custom = selected.tuning != null
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = muted.copy(alpha = .16f))
                        Row(
                            Modifier.fillMaxWidth().toggleable(custom, role = Role.Switch) { enabled ->
                                if (enabled) store.separate(selected, general, true) else deleting = selected
                            }.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Label("Personalizar saída", 15, ink, FontWeight.SemiBold, lines = 2)
                                Label(if (custom) "Ajustes exclusivos desta saída" else "Usando ajustes gerais", 13, muted, lines = 3)
                            }
                            Switch(custom, null)
                        }
                    }
                }
            }
            ItemRow(I.Tune, "Equalizador", selected.options(general).eqPreset.label,
                tail = { Icon(I.ChevronRight, null, tint = muted) }) { vm.show("eq") }
            Box {
                ItemRow(I.VolumeUp, "Volume uniforme", selected.mode.title(),
                    tail = { Icon(I.KeyboardArrowDown, null, tint = muted) }) { volumeMenu = true }
                DropdownMenu(volumeMenu, { volumeMenu = false }, Modifier.widthIn(max = 320.dp)) {
                    LevelMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = {
                                Column(Modifier.padding(vertical = 8.dp)) {
                                    Label(mode.title(), 15, if (selected.mode == mode) lilac else ink, FontWeight.Bold)
                                    Label(when (mode) {
                                        LevelMode.OFF -> "Mantém o volume original."
                                        LevelMode.TRACK -> "Reduz o volume das faixas mais altas."
                                        LevelMode.ALBUM -> "Preserva as diferenças de volume do álbum quando há dados."
                                    }, 13, muted, lines = 5)
                                }
                            },
                            trailingIcon = { if (selected.mode == mode) Icon(I.Check, null, tint = lilac) },
                            onClick = {
                                volumeMenu = false
                                if (owner === vm.app.profiles.active) store.leveling(selected, mode)
                            }
                        )
                    }
                }
            }
            if (selected.mode != LevelMode.OFF) {
                Label(
                    if (active) tags.summary(selected.mode) else "Sem dados de volume, o som permanece igual.",
                    13, muted, modifier = Modifier.padding(start = 60.dp, end = 20.dp, bottom = 14.dp), lines = 6
                )
            }
            HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = muted.copy(alpha = .16f))
            ItemRow(I.QueueMusic, "Minhas filas", "Crie ou retome uma fila",
                tail = { Icon(I.ChevronRight, null, tint = muted) }) { vm.go("multiQueue") }
        }
    }
    deleting?.let { captured->
        AlertDialog(onDismissRequest={deleting=null},title={Text("Usar os ajustes gerais?")},
            text={Text("Os ajustes salvos para ${captured.device?.label} serão removidos deste perfil.")},
            dismissButton={TextButton({deleting=null}){Text("Cancelar")}},
            confirmButton={TextButton({store.separate(captured,general,false);deleting=null}){Text("Usar gerais")}})
    }
}

private fun LevelMode.title() = when (this) {
    LevelMode.OFF -> "Desligado"
    LevelMode.TRACK -> "Por faixa"
    LevelMode.ALBUM -> "Por álbum"
}
