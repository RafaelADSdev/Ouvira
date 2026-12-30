package app.ouvira

import android.content.Intent
import kotlinx.coroutines.delay
import java.net.URI

internal val directAudioExtensions=setOf("mp3","m4a","ogg","flac","wav","aac","opus")
private val catalogDomains=setOf("youtube.com","youtu.be","youtube-nocookie.com","spotify.com","spotify.link",
    "googlevideo.com","scdn.co","spotifycdn.com") + serviceHosts.keys
private val sharedUrlPattern=Regex("""https?://[^\s<>]+""",RegexOption.IGNORE_CASE)

// Validate the authority as well as the parsed host before passing a URI to Android's network stack.
internal fun personalUrl(text:String):URI? = runCatching {
    require(text.length<=4096)
    val url=URI(text.trim())
    val host=url.host?.trimEnd('.')?.lowercase() ?: return null
    require(url.scheme.equals("https",true) && host.isNotEmpty() &&
        catalogDomains.none { host==it || host.endsWith(".$it") } &&
        url.rawUserInfo==null && url.rawFragment==null &&
        url.rawAuthority.lowercase() in listOf(host,"$host:443"))
    url
}.getOrNull()

internal fun audioLink(text:String):URI? = personalUrl(text)?.takeIf {
    it.path.substringAfterLast('/').substringAfterLast('.',"").lowercase() in directAudioExtensions
}

// Android shares can include a title or a note. Only the selected URL may travel
// outside the device, and only after the person confirms it.
private fun singleSharedUrl(text:String):String? {
    if(text.length>8192) return null
    val match=sharedUrlPattern.findAll(text).singleOrNull()?.value ?: return null
    return if(text.trim()==match) match else match.trimEnd('.',',',')','!')
}

internal fun sharedAudioLink(text:String):URI? = singleSharedUrl(text)?.let(::audioLink)

internal fun sharedDownloadPage(text:String):URI? {
    val link=singleSharedUrl(text)?.substringBefore('#') ?: return null
    return extractionUrl(link)?.takeUnless { audioLink(link)!=null }
}

internal fun downloadLink(text: String): String? = singleSharedUrl(text)?.let { link ->
    (sharedAudioLink(link) ?: sharedDownloadPage(link))?.toString() ?: musicPage(link)?.url
}

internal fun LibraryModel.acceptSharedLink(intent:Intent) {
    if(intent.action!=Intent.ACTION_SEND || intent.type!="text/plain")return
    if(FamilyGate.isProtected(app,app.profiles.active.id)) {
        task { delay(500); message("Links externos não estão disponíveis neste perfil.") }
        return
    }
    val text=intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    musicPage(text)?.let {
        if (it.publicPlaylistId() != null) {
            linkDraft = it.url
            go("downloads")
            return
        }
        sharedMusicPage=it
        go("discover")
        return
    }
    val url=sharedAudioLink(text) ?: sharedDownloadPage(text)
    if(url==null) {
        task { delay(500); message("Compartilhe um único link HTTPS de serviço, página ou arquivo de áudio.") }
        return
    }
    linkDraft=url.toString()
    go("downloads")
}
