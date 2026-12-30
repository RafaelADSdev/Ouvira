package app.ouvira

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI

internal fun Ouvira.downloadAccess(): MusicSearchAccess {
    val id = profiles.active.id
    return MusicSearchAccess(id, FamilyGate.revision(this).value, FamilyGate.isProtected(this, id))
}

internal class ReviewedAudio(val file: OfferedAudio, val access: MusicSearchAccess)

// Kept only in the current LibraryModel. Leaving Downloads or editing the URL cancels the scan.
internal class AudioPageReview(val page: URI, val access: MusicSearchAccess) {
    var options by mutableStateOf<List<OfferedAudio>>(emptyList())
        private set
    var selected by mutableStateOf<ReviewedAudio?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    val loading get() = error == null && options.isEmpty()
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        selected = null
    }

    fun select(item: OfferedAudio?) {
        if (item == null || item in options) selected = item?.let { ReviewedAudio(it, access) }
    }

    fun start(vm: LibraryModel, load: suspend (URI, () -> Unit) -> List<OfferedAudio> = { url, check ->
        findPageAudio(url, check)
    }) {
        val app = vm.app
        if (access.isProtected || app.downloadAccess() != access ||
            sharedDownloadPage(vm.linkDraft.orEmpty()) != page) return
        vm.pageReview?.cancel()
        vm.pageReview = this
        job = vm.task {
            val result = try {
                withContext(Dispatchers.IO) {
                    val wifi = app.readOptionsFor(access.profile).wifi
                    load(page) {
                        if (app.downloadAccess() != access) throw PersonalSourceException("O acesso ao perfil mudou.")
                        try {
                            app.checkDownloadNetwork(wifi)
                        } catch (_: IOException) {
                            throw PersonalSourceException(if (wifi) "Conecte-se a uma rede sem limite de dados e tente novamente."
                                else "Confira a conexão e tente novamente.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (vm.pageReview === this@AudioPageReview) error = (e as? PersonalSourceException)?.message
                    ?: "Não foi possível analisar a página. Tente novamente."
                return@task
            }
            if (vm.pageReview !== this@AudioPageReview || app.downloadAccess() != access) return@task
            if (result.isEmpty()) error = "Esta página não oferece arquivos de áudio para baixar. Tente um link direto ou um feed."
            else {
                options = result
                select(result.singleOrNull())
            }
        }
    }
}
