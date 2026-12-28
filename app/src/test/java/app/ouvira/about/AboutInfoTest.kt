package app.ouvira

import android.Manifest
import android.app.Application
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AboutInfoTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun value(label: String, television: Boolean = false) =
        readAboutSnapshot(app, television).sections.flatMap { it.facts }.first { it.label == label }.value

    @Test fun reportCarriesVersionAndNoPrivateData() {
        app.contentResolver.takePersistableUriPermission(
            Uri.parse("content://documentos/tree/Segredo%2Fconta%40exemplo.com"), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val report = aboutReport(readAboutSnapshot(app, false))

        assertTrue(report.contains("Versão: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"))
        assertTrue(report.contains("Pastas e arquivos liberados: 1 acesso"))
        val private = listOf("Segredo", "exemplo.com", "content:", "https:", app.filesDir.path, app.packageName,
            Build.MODEL, BuildConfig.OUVIRA_SUPABASE_URL, BuildConfig.OUVIRA_SUPABASE_KEY)
        private.filter { it.isNotBlank() }.forEach { assertFalse(it, report.contains(it, ignoreCase = true)) }
    }

    @Test fun microphoneFollowsTheSystemPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals("Não permitido", value("Microfone"))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals("Permitido", value("Microfone"))
    }

    @Test fun deviceTypeAndLabels() {
        assertEquals("TV", value("Tipo", television = true))
        assertEquals("Celular", value("Tipo"))
        assertEquals("Sem conexão", aboutConnection(false, true, false, false))
        assertEquals("Wi-Fi", aboutConnection(true, true, true, false))
        assertEquals("Cabo", aboutConnection(true, false, false, true))
        assertEquals("Outra rede", aboutConnection(true, false, false, false))
        assertEquals("Nenhum acesso", aboutAccessCount(0))
        assertEquals("2 acessos", aboutAccessCount(2))
        assertEquals("1,5 GB", aboutSize(1_500_000_000))
    }

    @Test fun protectedProfileGetsNoManagementDirections() {
        for (television in listOf(false, true)) {
            val text = aboutManagement(television, restricted = true).joinToString { "${it.title} ${it.body}" }
            listOf("Mais opções", "Perfis.", "Configurações", "desinstalar", "Limpar").forEach {
                assertFalse(it, text.contains(it, ignoreCase = true))
            }
            assertTrue(text.contains("responsável"))
        }
    }

    @Test fun copyPutsExactlyTheReportOnTheClipboard() {
        assertTrue(copyAboutReport(app, "linha 1\nlinha 2"))
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        assertEquals("linha 1\nlinha 2", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }
}
