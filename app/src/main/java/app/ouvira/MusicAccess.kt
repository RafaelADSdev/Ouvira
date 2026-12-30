package app.ouvira

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*

@Composable
internal fun musicAccess(vm: LibraryModel): () -> Unit {
    val app = vm.app
    val profile = remember(vm) { app.profiles.active }
    val activity = LocalActivity.current as MainActivity
    val prefs = remember(app) { app.getSharedPreferences("device_music", Context.MODE_PRIVATE) }
    val television = isTelevision()
    var pending by rememberSaveable { mutableStateOf("") }

    fun allowed() = profile === app.profiles.active && !FamilyGate.isProtected(app, profile.id)
    fun enable() {
        if (allowed() && app.canReadAudio()) vm.task { vm.dao.save(deviceMusic) }
    }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (pending == profile.id && allowed()) {
            if (granted) enable()
            else vm.message("Detecção desativada. Você pode escolher arquivos ou liberar o áudio em Pastas e contas.")
        }
        pending = ""
    }
    fun request() {
        if (!allowed()) return
        if (app.canReadAudio()) {
            enable()
        } else if (prefs.getBoolean("asked", false) && !activity.shouldShowRequestPermissionRationale(audioPermission)) {
            pending = profile.id
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")))
        } else {
            pending = profile.id
            prefs.edit().putBoolean("asked", true).apply()
            permission.launch(audioPermission)
        }
    }

    LaunchedEffect(vm) {
        if (!television && profile.id == FAMILY_PRINCIPAL && activity.intent.action == Intent.ACTION_MAIN &&
            !prefs.getBoolean("offered", false)) {
            prefs.edit().putBoolean("offered", true).apply()
            request()
        }
        vm.task { profile.files.repairLocalTitles() }
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (pending == profile.id && app.canReadAudio()) {
                enable()
                pending = ""
            }
            if (!allowed()) return@repeatOnLifecycle
            vm.sources.map { list -> list.any { it.id == deviceMusic.id } }.distinctUntilChanged().collectLatest { enabled ->
                if (!enabled || !app.canReadAudio()) return@collectLatest
                try {
                    app.contentResolver.musicChanges().collect {
                        // Collapse bursts from a single download and rescan on each return to the app.
                        delay(350)
                        if (allowed() && app.canReadAudio()) {
                            try { profile.files.sync(deviceMusic) }
                            catch (e: CancellationException) { throw e }
                            catch (_: java.io.IOException) { vm.message("Não foi possível atualizar a pasta Music.") }
                        }
                    }
                } catch (_: SecurityException) {
                    vm.message("Verifique a permissão de áudio em Pastas e contas.")
                }
            }
        }
    }
    return ::request
}
