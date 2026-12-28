package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable internal fun FamilyScreen(vm: LibraryModel, onBack: () -> Unit) {
    val profile = vm.app.profiles.active.id
    key(profile) { FamilyProfileScreen(vm, profile, onBack) }
}

@Composable private fun FamilyProfileScreen(vm: LibraryModel, profile: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { FamilyGate.store(context) }
    var pin by remember { mutableStateOf<FamilyPinStatus?>(null) }
    var showPin by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<FamilyEditor?>(null) }
    var review by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val owner = LocalLifecycleOwner.current
    val revision by store.revision.collectAsState()
    val rules = remember(store, profile, revision) { store.rules(profile) }
    val principal = profile == FAMILY_PRINCIPAL
    val scope = rememberCoroutineScope()
    val name = remember(profile) { vm.app.profiles.list()[profile] ?: "Perfil ativo" }

    LaunchedEffect(store) { pin = store.pinStatus() }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                editor?.close()
                editor = null
                showPin = false
                review = false
                feedback = null
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            editor?.close()
        }
    }

    fun save(change: (FamilyRules) -> FamilyRules) {
        val permit = editor ?: return
        scope.launch {
            feedback = if (store.update(permit, change)) null else "Não foi possível salvar a regra deste perfil."
        }
    }

    if (review && editor?.closed == false) {
        BackHandler { review = false }
        FamilyReviewScreen(vm, profile, rules, feedback, onBack = { review = false }, save = ::save)
        return
    }

    if (!showPin || !isTelevision()) Column(Modifier.fillMaxSize()) {
        Top("Família", onBack)
        if (editor?.closed == false) {
            FamilySettings(name, rules, feedback, save = ::save, onReview = { feedback = null; review = true })
        } else {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 24.dp + LocalPlayerInset.current),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(name, style = MaterialTheme.typography.titleLarge)
                when {
                    pin == null -> Text("Carregando a proteção…")
                    rules.damaged -> Text("Não foi possível ler as regras. A reprodução fica bloqueada neste perfil.")
                    pin == FamilyPinStatus.UNAVAILABLE -> Text("O PIN do responsável está indisponível neste aparelho.")
                    principal && pin == FamilyPinStatus.MISSING -> {
                        Text("Cadastre o PIN para proteger perfis secundários neste aparelho.")
                        Button({ showPin = true }) { Text("Cadastrar PIN do responsável") }
                    }
                    principal -> Text("PIN cadastrado. Abra o perfil secundário que deseja configurar e volte à área Família.")
                    pin == FamilyPinStatus.MISSING -> Text("Abra o perfil Principal e cadastre o PIN do responsável.")
                    else -> {
                        Text(if (rules.enabled) "Proteção ativa neste perfil." else "Proteção desativada neste perfil.")
                        Button({ showPin = true }) { Text("Desbloquear configurações") }
                    }
                }
            }
        }
    }

    if (showPin) FamilyPinPrompt(
        if (principal) "Cadastrar PIN do responsável" else "Desbloquear configurações",
        enroll = principal, onDismiss = { showPin = false },
        submit = { if (principal) store.enroll(profile, it) else store.verify(profile, it, forEditing = true) }
    ) { result ->
        showPin = false
        if (principal) pin = FamilyPinStatus.READY else editor = result.editor
    }
}

@Composable private fun FamilySettings(
    name: String,
    rules: FamilyRules,
    feedback: String?,
    save: ((FamilyRules) -> FamilyRules) -> Unit,
    onReview: () -> Unit
) {
    var showWindow by remember { mutableStateOf(false) }
    val padding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp + LocalPlayerInset.current)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text(name, style = MaterialTheme.typography.titleLarge)
            FamilyToggle("Proteção do perfil", rules.enabled) { enabled -> save { it.copy(enabled = enabled) } }
        }
        if (feedback != null) item { FamilyFeedback(feedback) }
        item {
            FamilyModePicker(rules.mode) { mode -> save { it.copy(mode = mode) } }
            FamilyToggle("Mostrar sugestões de classificação", rules.assistance) { enabled ->
                save { it.copy(assistance = enabled) }
            }
        }
        item { FamilyVolume(rules.volume) { volume -> save { it.copy(volume = volume) } } }
        item {
            Text("Horários permitidos", style = MaterialTheme.typography.titleMedium)
            if (rules.windows.isEmpty()) Text("Todos os horários") else Text("Os horários se repetem todos os dias.")
        }
        items(rules.windows, key = { "${it.start}-${it.end}" }) { window ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(window.label(), Modifier.weight(1f))
                TextButton({ save { it.copy(windows = it.windows - window) } }) { Text("Remover") }
            }
        }
        item {
            OutlinedButton({ showWindow = true }, enabled = rules.windows.size < FAMILY_MAX_WINDOWS) { Text("Adicionar horário") }
        }
        item { Button(onReview) { Text("Revisar faixas") } }
    }
    if (showWindow) FamilyWindowDialog(onDismiss = { showWindow = false }) { window ->
        showWindow = false
        save { current ->
            if (window in current.windows || current.windows.size >= FAMILY_MAX_WINDOWS) current
            else current.copy(windows = (current.windows + window).sortedBy { it.start })
        }
    }
}

@Composable private fun FamilyToggle(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun FamilyModePicker(mode: FamilyMode, onChange: (FamilyMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ExposedDropdownMenuBox(open, { open = it }) {
            OutlinedTextField(mode.title, {}, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                readOnly = true, label = { Text("Política do perfil") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) })
            ExposedDropdownMenu(open, { open = false }) {
                FamilyMode.entries.forEach { choice ->
                    DropdownMenuItem({ Text(choice.title) }, { open = false; onChange(choice) })
                }
            }
        }
        Text(mode.description, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun FamilyVolume(limit: Int, onChange: (Int) -> Unit) {
    var percent by remember(limit) { mutableFloatStateOf(limit.toFloat()) }
    Text("Volume máximo do Ouvira · ${percent.roundToInt()}%", style = MaterialTheme.typography.titleMedium)
    Slider(percent, { percent = it }, valueRange = 0f..100f, onValueChangeFinished = { onChange(percent.roundToInt()) })
    Text("Caixas e amplificadores externos têm controle de volume próprio.", style = MaterialTheme.typography.bodySmall)
}

@Composable private fun FamilyWindowDialog(onDismiss: () -> Unit, onSave: (FamilyWindow) -> Unit) {
    var start by remember { mutableStateOf("08:00") }
    var end by remember { mutableStateOf("21:00") }
    val first = parseFamilyTime(start)
    val last = parseFamilyTime(end)
    val valid = first != null && last != null && first != last
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Adicionar horário") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(start, { start = it.take(5) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Início (HH:mm)") })
                OutlinedTextField(end, { end = it.take(5) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Fim (HH:mm)") })
                if (first != null && last != null) {
                    if (last < first) Text("Termina no dia seguinte.")
                    if (last == first) FamilyFeedback("Escolha horários diferentes para início e fim.")
                }
            }
        },
        confirmButton = {
            TextButton({ if (first != null && last != null && first != last) onSave(FamilyWindow(first, last)) }, enabled = valid) {
                Text("Adicionar")
            }
        }, dismissButton = { TextButton(onDismiss) { Text("Cancelar") } })
}

@Composable internal fun FamilyFeedback(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
