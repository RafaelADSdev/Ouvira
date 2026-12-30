package app.ouvira

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import java.util.Locale

internal data class AboutFact(val label: String, val value: String)
internal data class AboutSection(val title: String, val facts: List<AboutFact>)
internal data class AboutText(val title: String, val body: String)

/**
 * Local diagnosis shown by the About screen and copied in its report. Values come from a fixed
 * vocabulary, numbers and version strings. Never add names, accounts, identifiers, addresses,
 * paths, URLs or anything read from the library.
 */
internal data class AboutSnapshot(val sections: List<AboutSection>)

/** Reads the current state from Android only. Makes no network request and asks for no permission. */
internal fun readAboutSnapshot(context: Context, television: Boolean): AboutSnapshot = AboutSnapshot(listOf(
    AboutSection("Aplicativo", aboutApp()),
    AboutSection("Permissões", aboutPermissions(context)),
    AboutSection("Rede", aboutNetwork(context)),
    AboutSection("Aparelho", aboutDevice(context, television)),
))

internal fun aboutReport(snapshot: AboutSnapshot): String = buildString {
    append("Relatório técnico do Ouvira")
    snapshot.sections.forEach { section ->
        append("\n\n").append(section.title)
        section.facts.forEach { append("\n- ").append(it.label).append(": ").append(it.value) }
    }
}

private fun aboutApp(): List<AboutFact> {
    val online = BuildConfig.OUVIRA_SUPABASE_URL.isNotBlank() && BuildConfig.OUVIRA_SUPABASE_KEY.isNotBlank()
    return listOf(
        AboutFact("Versão", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"),
        AboutFact("Compilação", if (BuildConfig.DEBUG) "Depuração" else "Final"),
        AboutFact("Conta online nesta instalação", if (online) "Configurada" else "Não configurada"),
    )
}

private class AboutRuntimePermission(val id: String, val label: String, val since: Int = 0)

/** Only the ones the installed manifest declares are listed. */
private val aboutRuntimePermissions = listOf(
    AboutRuntimePermission(Manifest.permission.RECORD_AUDIO, "Microfone"),
    AboutRuntimePermission(Manifest.permission.CAMERA, "Câmera"),
    AboutRuntimePermission(Manifest.permission.BLUETOOTH_CONNECT, "Aparelhos Bluetooth", 31),
    AboutRuntimePermission(Manifest.permission.NEARBY_WIFI_DEVICES, "Aparelhos Wi-Fi próximos", 33),
    AboutRuntimePermission(Manifest.permission.ACCESS_FINE_LOCATION, "Localização precisa"),
    AboutRuntimePermission(Manifest.permission.ACCESS_COARSE_LOCATION, "Localização aproximada"),
    AboutRuntimePermission(Manifest.permission.READ_MEDIA_AUDIO, "Áudio do aparelho", 33),
    AboutRuntimePermission(Manifest.permission.READ_EXTERNAL_STORAGE, "Leitura do armazenamento"),
)

private fun aboutPermissions(context: Context): List<AboutFact> {
    val declared = runCatching {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.toSet()
    }.getOrNull()
    val runtime = if (declared == null) {
        listOf(AboutFact("Permissões do app", "Indisponível"))
    } else aboutRuntimePermissions.filter { it.id in declared && Build.VERSION.SDK_INT >= it.since &&
        (it.id != Manifest.permission.READ_EXTERNAL_STORAGE || Build.VERSION.SDK_INT < 33) }.map {
        val granted = context.checkSelfPermission(it.id) == PackageManager.PERMISSION_GRANTED
        AboutFact(it.label, if (granted) "Permitido" else "Não permitido")
    }
    val notifications = runCatching {
        if (requireNotNull(context.getSystemService(NotificationManager::class.java)).areNotificationsEnabled())
            "Ativadas" else "Desativadas"
    }.getOrDefault("Indisponível")
    val files = runCatching { aboutAccessCount(context.contentResolver.persistedUriPermissions.size) }
        .getOrDefault("Indisponível")
    return runtime + AboutFact("Notificações", notifications) + AboutFact("Pastas e arquivos liberados", files)
}

internal fun aboutAccessCount(count: Int) = when (count) {
    0 -> "Nenhum acesso"
    1 -> "1 acesso"
    else -> "$count acessos"
}

internal fun aboutConnection(online: Boolean, wifi: Boolean, mobile: Boolean, cable: Boolean): String = when {
    !online -> "Sem conexão"
    wifi -> "Wi-Fi"
    cable -> "Cabo"
    mobile -> "Rede móvel"
    else -> "Outra rede"
}

private fun aboutNetwork(context: Context): List<AboutFact> = runCatching {
    val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    val capabilities = manager.activeNetwork?.let { manager.getNetworkCapabilities(it) }
    fun uses(transport: Int) = capabilities?.hasTransport(transport) == true
    val connection = AboutFact("Conexão", aboutConnection(capabilities != null,
        uses(NetworkCapabilities.TRANSPORT_WIFI), uses(NetworkCapabilities.TRANSPORT_CELLULAR),
        uses(NetworkCapabilities.TRANSPORT_ETHERNET)))
    if (capabilities == null) listOf(connection) else listOf(
        connection,
        AboutFact("Internet", if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            "Confirmada pelo Android" else "Não confirmada pelo Android"),
        AboutFact("Rede com franquia", if (manager.isActiveNetworkMetered) "Sim" else "Não"),
        AboutFact("VPN", if (uses(NetworkCapabilities.TRANSPORT_VPN)) "Ativa" else "Não detectada"),
    )
}.getOrDefault(listOf(AboutFact("Conexão", "Indisponível")))

private fun aboutDevice(context: Context, television: Boolean): List<AboutFact> {
    val packages = context.packageManager
    fun has(feature: String) = if (packages.hasSystemFeature(feature)) "Sim" else "Não"
    val type = when {
        television -> "TV"
        context.resources.configuration.smallestScreenWidthDp >= 600 -> "Tablet"
        else -> "Celular"
    }
    val release = Build.VERSION.RELEASE.orEmpty().filter { it.isLetterOrDigit() || it == '.' }.take(16)
    val play = runCatching {
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS)
            "Disponível" else "Indisponível ou desatualizado"
    }.getOrDefault("Indisponível")
    val storage = runCatching { aboutSize(StatFs(context.filesDir.path).availableBytes) }
        .getOrDefault("Indisponível")
    val memory = runCatching {
        val info = ActivityManager.MemoryInfo()
        requireNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(info)
        aboutSize(info.totalMem)
    }.getOrDefault("Indisponível")
    return listOf(
        AboutFact("Tipo", type),
        AboutFact("Android", "$release (API ${Build.VERSION.SDK_INT})"),
        AboutFact("Espaço interno livre", storage),
        AboutFact("Memória total", memory),
        AboutFact("Tela de toque", has(PackageManager.FEATURE_TOUCHSCREEN)),
        AboutFact("Microfone no aparelho", has(PackageManager.FEATURE_MICROPHONE)),
        AboutFact("Google Play Services", play),
    )
}

internal fun aboutSize(bytes: Long): String =
    String.format(Locale.forLanguageTag("pt-BR"), "%.1f GB", bytes / 1_000_000_000.0)

internal val aboutPrivacy = listOf(
    AboutText("O que fica no aparelho",
        "Biblioteca, filas, favoritas, histórico e preferências são guardados neste aparelho. " +
            "O backup automático do Android está desativado para o Ouvira."),
    AboutText("Músicas do celular",
        "Com sua permissão, o Ouvira procura músicas na pasta Music e nas subpastas do celular. " +
            "Você pode remover essa pasta em Pastas e contas e continuar escolhendo arquivos manualmente."),
    AboutText("Google Drive (opcional)",
        "Ao conectar, o Ouvira pede acesso somente de leitura e busca listas e músicas direto no Google, " +
            "sem servidor intermediário do Ouvira."),
    AboutText("Conta Ouvira e recursos online (opcionais)",
        "A conta usa um serviço online para entrar, sincronizar o que você escolher e usar recursos " +
            "compartilhados. Esse serviço recebe os dados da conta e os necessários a cada recurso."),
    AboutText("Buscas em outros serviços",
        "Pesquisas de informações, capas ou músicas em serviços externos enviam os termos ao serviço " +
            "escolhido, que também pode registrar seu endereço de rede."),
    AboutText("Microfone",
        "Usado no reconhecimento de música quando você inicia uma captura. O trecho é comparado no aparelho."),
    AboutText("Outros aparelhos",
        "Ouvira Connect, Google Cast e biblioteca do PC se comunicam com os aparelhos que você escolher. " +
            "Ao transmitir, o áudio vai para o receptor."),
)

/** A protected profile gets no directions to the places that manage data. */
internal fun aboutManagement(television: Boolean, restricted: Boolean): List<AboutText> {
    if (restricted) return listOf(AboutText("Perfil protegido",
        "Para rever contas, arquivos, histórico ou permissões, peça ajuda ao responsável."))
    val start = if (television) "Na TV, comece pelo início ou por Perfis." else "No celular, abra Mais opções."
    return listOf(
        AboutText("No Ouvira", "$start Conta Ouvira cuida do acesso e da sincronização. Pastas e contas cuida " +
            "das pastas e do Google Drive. Downloads cuida das cópias offline. Em Minha escuta é possível " +
            "apagar os tempos de escuta."),
        AboutText("No Android", "Em Configurações, procure Apps, Ouvira e Permissões ou Notificações."),
        AboutText("Na sua Conta Google", "Para revogar o acesso ao Drive, procure as conexões com apps de terceiros."),
        AboutText("Antes de limpar ou desinstalar", "Limpar os dados ou desinstalar apaga o que o app guarda " +
            "internamente. Cópias salvas em uma pasta escolhida por você podem continuar lá. Exporte um backup " +
            "da biblioteca antes, se quiser preservá-la."),
    )
}
