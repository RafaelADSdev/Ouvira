package app.ouvira

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.google.android.gms.auth.api.identity.AuthorizationRequest as GoogleRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues

internal const val SPOTIFY_CALLBACK = "app.ouvira.spotify://oauth/callback"
private const val YOUTUBE_READ = "https://www.googleapis.com/auth/youtube.readonly"

internal fun spotifyAuthorization(clientId: String): AuthorizationRequest {
    require(clientId.matches(Regex("[A-Za-z0-9]{32}")))
    val config = AuthorizationServiceConfiguration(
        "https://accounts.spotify.com/authorize".toUri(),
        "https://accounts.spotify.com/api/token".toUri()
    )
    // AppAuth generates a fresh state and PKCE verifier. No private Spotify scopes are requested.
    return AuthorizationRequest.Builder(config, clientId, ResponseTypeValues.CODE, SPOTIFY_CALLBACK.toUri())
        .build().also { check(it.codeVerifierChallengeMethod == "S256" && !it.state.isNullOrEmpty()) }
}

internal fun spotifyReplyMatches(request: AuthorizationRequest, reply: AuthorizationResponse): Boolean =
    !reply.authorizationCode.isNullOrBlank() && reply.state == request.state &&
        reply.request.state == request.state && reply.request.codeVerifier == request.codeVerifier &&
        reply.request.clientId == request.clientId && reply.request.redirectUri == request.redirectUri &&
        reply.request.configuration.tokenEndpoint == request.configuration.tokenEndpoint

internal fun youtubeAuthorization(): GoogleRequest = GoogleRequest.builder()
    .setRequestedScopes(listOf(Scope(YOUTUBE_READ))).build()

/** Access lasts only for this search screen and profile revision. Nothing is saved to disk. */
internal class CatalogSession(private val owner: MusicSearchAccess) {
    private val connections = mutableStateMapOf<OnlineService, OnlineCatalogAdapter>()
    val adapters get() = connections.values.toList()
    var pending by mutableStateOf<OnlineService?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    fun connected(service: OnlineService) = service in connections
    fun begin(service: OnlineService, current: MusicSearchAccess?): Boolean {
        if (owner.isProtected || current != owner || pending != null || service == OnlineService.YOUTUBE_MUSIC) return false
        message = null
        pending = service
        return true
    }

    fun finish(service: OnlineService, current: MusicSearchAccess?, token: String?, canceled: Boolean = false) {
        if (pending != service) return
        pending = null
        if (owner.isProtected || current != owner || canceled) return
        if (token.isNullOrBlank()) {
            message = "Não foi possível conectar o ${service.label}. Confira a conta e o acesso do aplicativo."
            return
        }
        connections[service] = when (service) {
            OnlineService.YOUTUBE -> YouTubeMetadata(token)
            OnlineService.SPOTIFY -> SpotifyMetadata(token)
            OnlineService.YOUTUBE_MUSIC -> return
        }
    }

    fun forget(service: OnlineService) {
        connections.remove(service)
        message = null
    }

    fun close() {
        connections.clear()
        pending = null
        message = null
    }
}

/** Keep launchers attached outside the lazy list, including while Android shows its consent activity. */
@Composable
internal fun rememberCatalogLogin(
    session: CatalogSession,
    current: () -> MusicSearchAccess?,
): (OnlineService) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val spotify = remember(session) { lazy { AuthorizationService(context) } }
    var request by remember(session) { mutableStateOf<AuthorizationRequest?>(null) }
    val youtube = OnlineService.YOUTUBE
    val source = OnlineService.SPOTIFY
    DisposableEffect(session) {
        onDispose {
            session.close()
            if (spotify.isInitialized()) spotify.value.dispose()
        }
    }
    val googleLogin = rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
        if (session.pending != youtube) return@rememberLauncherForActivityResult
        val token = runCatching {
            val data = requireNotNull(result.data)
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data).accessToken
        }.getOrNull()
        session.finish(youtube, current(), token, result.resultCode == Activity.RESULT_CANCELED)
    }
    val spotifyLogin = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val expected = request ?: return@rememberLauncherForActivityResult
        request = null
        if (session.pending != source) return@rememberLauncherForActivityResult
        val reply = runCatching { result.data?.let(AuthorizationResponse::fromIntent) }.getOrNull()
        if (result.resultCode != Activity.RESULT_OK || reply == null || !spotifyReplyMatches(expected, reply) ||
            current()?.isProtected != false
        ) {
            session.finish(source, current(), null, result.resultCode == Activity.RESULT_CANCELED)
            return@rememberLauncherForActivityResult
        }
        try {
            spotify.value.performTokenRequest(reply.createTokenExchangeRequest()) { response, _ ->
                session.finish(source, current(), response?.accessToken)
            }
        } catch (_: Exception) {
            session.finish(source, current(), null)
        }
    }
    return login@{ service ->
        val access = current()
        if (!session.begin(service, access)) return@login
        scope.launch {
            try {
                when (service) {
                    youtube -> {
                        val response = Identity.getAuthorizationClient(context).authorize(youtubeAuthorization()).await()
                        if (session.pending != service || access != current()) {
                            session.finish(service, current(), null)
                        } else if (response.hasResolution()) {
                            googleLogin.launch(IntentSenderRequest.Builder(requireNotNull(response.pendingIntent)).build())
                        } else session.finish(service, current(), response.accessToken)
                    }
                    source -> {
                        val pending = spotifyAuthorization(BuildConfig.OUVIRA_SPOTIFY_CLIENT_ID)
                        request = pending
                        spotifyLogin.launch(spotify.value.getAuthorizationRequestIntent(pending))
                    }
                    else -> Unit
                }
            } catch (e: CancellationException) {
                session.finish(service, current(), null, canceled = true)
                throw e
            } catch (_: Exception) {
                request = null
                session.finish(service, current(), null)
            }
        }
    }
}

@Composable
internal fun CatalogLoginAction(
    service: OnlineService,
    session: CatalogSession,
    login: (OnlineService) -> Unit,
    forget: () -> Unit,
) {
    if (service == OnlineService.YOUTUBE_MUSIC ||
        (service == OnlineService.SPOTIFY && BuildConfig.OUVIRA_SPOTIFY_CLIENT_ID.isBlank())) return
    var review by remember(service, session) { mutableStateOf(false) }
    val connected = session.connected(service)
    if (connected) {
        TextButton(onClick = forget) { Text("Encerrar consulta ao ${service.label}") }
    } else {
        OutlinedButton(onClick = { review = true }, enabled = session.pending == null, modifier = Modifier.fillMaxWidth()) {
            Text(when {
                session.pending == service -> "Conectando…"
                service == OnlineService.YOUTUBE -> "Usar uma conta do YouTube"
                else -> "Conectar ${service.label} para buscar aqui"
            })
        }
        session.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    if (review) AlertDialog(
        onDismissRequest = { review = false },
        title = { Text("Pesquisar no ${service.label}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (service == OnlineService.YOUTUBE)
                    "O Google pedirá acesso de leitura à sua conta do YouTube. O Ouvira consulta títulos e canais. Sua conexão do Drive fica separada."
                else "O Spotify abrirá o login no navegador. O Ouvira consulta títulos e artistas públicos, sem pedir acesso às suas playlists privadas.")
                Text("Só as buscas e os links desse serviço são enviados. A sessão fica nesta tela. A consulta não inclui o download do áudio.")
            }
        },
        dismissButton = { TextButton({ review = false }) { Text("Cancelar") } },
        confirmButton = { TextButton({ review = false; login(service) }) { Text("Conectar") } },
    )
}
