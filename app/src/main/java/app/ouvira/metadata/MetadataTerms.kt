package app.ouvira

/** Title, artist and album as suggested locally or as reviewed before a search. */
internal data class MetadataTerms(val title:String,val artist:String="",val album:String="") {
    fun trimmed()=MetadataTerms(title.trim(),artist.trim(),album.trim())
}

private val metadataPlaceholders=setOf("artista desconhecido","google drive","sem álbum","sem album","<unknown>","unknown")
internal fun metadataKnown(value:String)=value.trim().takeUnless { it.lowercase() in metadataPlaceholders }.orEmpty()

private const val METADATA_AUDIO="mp3|m4a|aac|ogg|opus|flac|wav|wma|weba|webm|amr|aiff|aif|mka|mp4|3gp|mid"
private val metadataExtension=Regex("\\.($METADATA_AUDIO)$",RegexOption.IGNORE_CASE)
// Braces are escaped inside the classes because Android uses ICU regular expressions.
private val metadataNoise=Regex("[(\\[\\{][^()\\[\\]\\{\\}]*(?<!\\p{L})"+
    "(official|oficial|lyrics?|letra|v[ií]deo|clipe|[áa]udio|visualizer|hd|hq|4k|\\d{2,3} ?kbps)"+
    "(?!\\p{L})[^()\\[\\]\\{\\}]*[)\\]\\}]",RegexOption.IGNORE_CASE)
private val metadataTrack=Regex("^(?:\\d{1,3}\\s*[.)]\\s+|\\d{1,3}\\s+-\\s+|0\\d[\\s._)\\-]+|\\d-\\d{2}[\\s.\\-]+)")
private val metadataDash=Regex("\\s+[-–—]\\s+")

private fun metadataField(value:String)=value.filterNot { it.isISOControl() }.trim().take(200).trim()

/** Works offline. Blank artist or album means that the file name does not tell. */
internal fun suggestFromFileName(fileName:String):MetadataTerms {
    val base=fileName.replace(metadataExtension,"")
    val text=base.replace('_',' ').replace(metadataNoise," ").replace(Regex("\\s+")," ").trim()
    var parts=text.replaceFirst(metadataTrack,"").split(metadataDash).map { it.trim() }.filter { it.isNotEmpty() }
    // In "Artist - 05 - Title" the number between names is the track position.
    if(parts.size>2) parts=parts.filterIndexed { i,part -> i==0 || i==parts.lastIndex || !part.all { it.isDigit() } }
    if(parts.size>1) parts=parts.dropLast(1)+parts.last().replaceFirst(Regex("^0\\d[\\s.)]+"),"")
    return when(parts.size) {
        0 -> MetadataTerms(metadataField(base))
        1 -> MetadataTerms(metadataField(parts[0]))
        2 -> MetadataTerms(metadataField(parts[1]),metadataField(parts[0]))
        else -> MetadataTerms(metadataField(parts.drop(2).joinToString(" - ")),metadataField(parts[0]),metadataField(parts[1]))
    }
}

private val metadataRecorder=Regex("^(aud|ptt|rec|voz|vid|img)[-_ ]|\\d{6,}|grava[çc]|recording|whatsapp|^[áa]udio[-_ ]*\\d",
    RegexOption.IGNORE_CASE)

/**
 * Starting point for the review dialog. A title that is only the file name is cleaned first,
 * and a voice note or an automatic recording name is never offered for sending.
 */
internal fun initialSearchTerms(title:String,artist:String,album:String,fileName:String):MetadataTerms {
    val base=fileName.replace(metadataExtension,"")
    if(title.trim()!=base.trim() && title.trim()!=fileName.trim())
        return MetadataTerms(title.trim(),metadataKnown(artist),metadataKnown(album))
    if(metadataRecorder.containsMatchIn(base))
        return MetadataTerms("",metadataKnown(artist),metadataKnown(album))
    val guess=suggestFromFileName(fileName)
    return MetadataTerms(guess.title,metadataKnown(artist).ifEmpty { guess.artist },
        metadataKnown(album).ifEmpty { guess.album })
}

private val metadataPrivate=listOf(
    "[^\\s@]+@[^\\s@]+\\.[^\\s@]+",
    "://|^(content|file|doc|drive):|www\\.",
    "\\\\|^~?/|/[^/\\s]+/",
    "\\.($METADATA_AUDIO)(?![\\p{L}\\d])",
    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
    "\\d{8,}",
    "(?<!\\S)(?=\\S*\\d)(?=\\S*[a-z])[a-z0-9_\\-]{25,}(?!\\S)"
).map { Regex(it,RegexOption.IGNORE_CASE) }

private const val LOCAL_QUALIFIER =
    "tradução|traducao|legendad[oa]|com legendas?|subtitled|translation|lyrics?|letra|" +
        "(?:vídeo|video|clipe|áudio|audio) oficial|official (?:music )?(?:video|audio)|visualizer"
private const val LOCAL_QUALIFIER_SEPARATOR = """(?:\s*[/+&|]\s*|\s+[-–—]\s+)"""
private val localQualifierSeparator = Regex(LOCAL_QUALIFIER_SEPARATOR)
private val localQualifierText =
    "(?:$LOCAL_QUALIFIER)(?:$LOCAL_QUALIFIER_SEPARATOR(?:$LOCAL_QUALIFIER))*"
private val localQualifier = Regex(localQualifierText, RegexOption.IGNORE_CASE)
private val localQualifierSuffix = Regex(
    """(?:\($localQualifierText\)|\[$localQualifierText\]|\{$localQualifierText\})\s*$""",
    RegexOption.IGNORE_CASE
)
private val localPlaceholders =
    setOf("desconhecido", "titulo desconhecido", "unknown title", "unknown artist", "sem titulo", "untitled")
private val localWhitespace = Regex("\\s+")

private fun localIdentityField(value: String): String =
    metadataKnown(value).takeIf { text ->
        text.any(Char::isLetterOrDigit) && text.folded() !in localPlaceholders &&
            text.none(Char::isISOControl) && text.length <= 200 &&
            metadataPrivate.none { it.containsMatchIn(text) }
    }.orEmpty()

/** Fills gaps from a local file name. Multi-part names require user review. */
internal fun Song.withLocalIdentity(): Song {
    val base = fileName.replace(metadataExtension, "")
    if (metadataRecorder.containsMatchIn(base)) return this

    val titleKey = title.folded()
    val qualifierFragment = title.trim().trim('(', ')', '[', ']', '{', '}').trim()
    val brokenQualifier = qualifierFragment != title.trim() && localQualifier.matches(qualifierFragment)
    var name = base.replace('_', ' ').replace(localWhitespace, " ").trimStart().replaceFirst(metadataTrack, "")
    var confirmedQualifier = false
    // Strip suffixes before splitting on dashes, retaining spaces around the artist separator.
    while (true) {
        val suffix = localQualifierSuffix.find(name) ?: break
        val qualifiers = suffix.value.trimEnd().drop(1).dropLast(1)
        confirmedQualifier = confirmedQualifier || qualifiers.folded() == titleKey ||
            localQualifierSeparator.split(qualifiers).any { it.folded() == titleKey }
        name = name.substring(0, suffix.range.first)
    }
    val knownTitle = localIdentityField(title).takeUnless {
        titleKey == base.folded() || titleKey == fileName.folded() || brokenQualifier || confirmedQualifier
    }.orEmpty()
    val knownArtist = localIdentityField(artist)
    if (knownTitle.isNotEmpty() && knownArtist.isNotEmpty()) return this

    val parts = name.split(metadataDash)
    if (parts.size > 2) return this
    val titlePart = parts.last().trim()
    if (titlePart.endsWith(" -") || titlePart.endsWith(" –") || titlePart.endsWith(" —")) return this
    val guessedTitle = localIdentityField(titlePart)
    if (guessedTitle.isEmpty()) return this
    val guessedArtist = if (parts.size == 2) localIdentityField(parts.first()) else ""
    if (parts.size == 2 && guessedArtist.none(Char::isLetter)) return this
    if (parts.size == 1 && guessedTitle.none(Char::isLetter)) return this
    if (guessedArtist.isNotEmpty() &&
        (knownTitle.isNotEmpty() && knownTitle.folded() != guessedTitle.folded() ||
            knownArtist.isNotEmpty() && knownArtist.folded() != guessedArtist.folded())) return this

    val correctedTitle = if (knownTitle.isEmpty()) guessedTitle else title
    val correctedArtist = if (knownArtist.isEmpty() && guessedArtist.isNotEmpty()) guessedArtist else artist
    return if (correctedTitle == title && correctedArtist == artist) this
    else copy(title = correctedTitle, artist = correctedArtist)
}

/** Why these terms must not leave the device, or null. [reserved] holds internal values of the track. */
internal fun MetadataTerms.problem(reserved:List<String> = emptyList()):String? {
    val values=listOf(title,artist,album).map { it.trim() }
    if(values[0].isEmpty()) return "Informe o título que será procurado."
    if(values.any { it.length>200 || it.any(Char::isISOControl) })
        return "Use até 200 caracteres por campo, sem quebras de linha."
    val exposed=values.filter { it.isNotEmpty() }.any { value ->
        metadataPrivate.any { it.containsMatchIn(value) } ||
            reserved.any { it.isNotBlank() && it.equals(value,true) }
    }
    return if(exposed) "Um termo parece conter e-mail, link, caminho, nome de arquivo ou identificador. Remova antes de enviar."
    else null
}
