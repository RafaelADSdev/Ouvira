package app.ouvira

import java.net.URLEncoder
import java.text.Normalizer

internal enum class MusicSearchService(
    val label: String,
    val host: String,
    private val searchPath: String,
) {
    SPOTIFY("Spotify", "open.spotify.com", "/search/"),
    YOUTUBE_MUSIC("YouTube Music", "music.youtube.com", "/search?q="),
    DEEZER("Deezer", "www.deezer.com", "/br/search/"),
    APPLE_MUSIC("Apple Music", "music.apple.com", "/br/search?term="),
    SOUNDCLOUD("SoundCloud", "soundcloud.com", "/search?q="),
    LAST_FM("Last.fm", "www.last.fm", "/search?q="),
    AMAZON_MUSIC("Amazon Music", "music.amazon.com.br", "/search/");

    internal fun url(terms: String): String {
        val encoded = URLEncoder.encode(terms, "UTF-8").replace("+", "%20").replace("*", "%2A")
        return "https://$host$searchPath$encoded"
    }
}

internal const val MUSIC_SEARCH_LIMIT = 180

private val privateDelimiters = Regex("""[/\\@%|]|\p{Cc}|\p{Cf}""")
private val searchCharacter = Regex("""[\p{L}\p{N}]""")
private val linkOrFile = Regex(
    """\b[a-z][a-z0-9+.-]*:(?=\S)|\b(?:www\.|[\w-]+\.(?:com|net|org|info|io|br|fm|dev|app|me|xyz|cloud|test|local|example|invalid)\b)|""" +
        """\b(?:\d{1,3}\.){3}\d{1,3}\b|""" +
        """\.(?:mp3|flac|wav|m4a|m4b|aac|ogg|oga|opus|wma|alac|aif|aiff|amr|mp4|mkv|webm|lrc|m3u8?|pls|cue|csv|json|xml|txt|zip)\b""",
    RegexOption.IGNORE_CASE,
)
private val privateIdentifier = Regex(
    """\b(?:[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}|[a-f0-9]{32,}|YouTube\s+[\w-]{11})\b|""" +
        """(?<![\w-])(?=[\w-]*\d)[a-z0-9_-]{20,}(?![\w-])|""" +
        """\b(?:bearer\s+|(?:[\w-]*token|api[_ -]?key|authorization|password)\s*[:=]\s*)\S+""",
    RegexOption.IGNORE_CASE,
)

internal fun musicSearchTerms(input: String): String? {
    if (input.length > MUSIC_SEARCH_LIMIT) return null
    val terms = input.trim()
    val inspected = Normalizer.normalize(input, Normalizer.Form.NFKC)
    if (privateDelimiters.containsMatchIn(inspected) || linkOrFile.containsMatchIn(inspected) ||
        privateIdentifier.containsMatchIn(inspected) || !searchCharacter.containsMatchIn(terms)
    ) return null
    return terms
}

internal data class MusicSearchAccess(val profile: String, val revision: Long, val isProtected: Boolean)

internal class MusicSearchReview private constructor(
    val service: MusicSearchService,
    val terms: String,
    private val reviewedAccess: MusicSearchAccess,
) {
    private var pending = true

    fun cancel() {
        pending = false
    }

    fun confirm(access: MusicSearchAccess?, open: (String) -> Unit): Boolean {
        val allowed = pending && access == reviewedAccess
        pending = false
        if (!allowed) return false
        open(service.url(terms))
        return true
    }

    companion object {
        fun prepare(service: MusicSearchService, input: String, access: MusicSearchAccess?): MusicSearchReview? {
            if (access == null || access.isProtected) return null
            val terms = musicSearchTerms(input) ?: return null
            return MusicSearchReview(service, terms, access)
        }
    }
}
