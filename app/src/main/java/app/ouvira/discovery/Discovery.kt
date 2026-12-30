package app.ouvira

import java.net.URI

internal data class MusicPage(val service:String,val url:String)

internal val serviceHosts = mapOf(
    "open.spotify.com" to "Spotify", "spotify.link" to "Spotify",
    "music.youtube.com" to "YouTube Music", "youtube.com" to "YouTube",
    "www.youtube.com" to "YouTube", "m.youtube.com" to "YouTube", "youtu.be" to "YouTube",
    "music.apple.com" to "Apple Music", "music.amazon.com" to "Amazon Music",
    "music.amazon.com.br" to "Amazon Music", "www.deezer.com" to "Deezer",
    "deezer.com" to "Deezer", "link.deezer.com" to "Deezer",
    "soundcloud.com" to "SoundCloud", "on.soundcloud.com" to "SoundCloud",
    "www.last.fm" to "Last.fm", "last.fm" to "Last.fm"
)

// Shared text may include the person's own message. Never forward it to a provider.
internal fun musicPage(text:String):MusicPage? {
    if(text.length>8192)return null
    val links=Regex("https?://[^\\s<>]+",RegexOption.IGNORE_CASE).findAll(text)
    val raw=links.singleOrNull()?.value?.trimEnd('.',',',')','!') ?: return null
    val uri=runCatching { URI(raw) }.getOrNull() ?: return null
    val host=uri.host?.lowercase() ?: return null
    val name=serviceHosts[host] ?: return null
    if(!uri.scheme.equals("https",true) || uri.rawUserInfo!=null || uri.port !in listOf(-1,443) || uri.path.length<2 ||
        uri.rawAuthority.lowercase() !in listOf(host,"$host:443") || raw.length>4096)return null
    return MusicPage(name,uri.toASCIIString())
}

internal fun ImportTrack.servicePage():MusicPage? {
    val ref=reference
    return when {
        ref.matches(Regex("spotify:(track|episode):[A-Za-z0-9]{22}")) ->
            musicPage("https://open.spotify.com/"+ref.removePrefix("spotify:").replace(':','/'))
        ref.matches(Regex("YouTube [A-Za-z0-9_-]{11}")) ->
            musicPage("https://music.youtube.com/watch?v="+ref.substringAfter(' '))
        else -> null
    }
}

internal data class Unresolved(val listId:String,val playlist:String,val position:Int,
                               val track:ImportTrack,val reason:ImportMatchKind) {
    val key get()="$listId|$position"
    val hint get()=when(reason){
        ImportMatchKind.REVIEW->"Conferir versão"
        ImportMatchKind.UNAVAILABLE->"Vínculo indisponível"
        else->if(track.title.isEmpty() && track.reference.isNotEmpty()) "Só há referência" else "Não encontrada"
    }
}

internal fun unresolved(lists:List<ImportedPlaylist>,index:LibraryIndex):List<Unresolved> {
    val matcher=ImportMatcher(index)
    val cache=mutableMapOf<ImportEntry,ImportMatchKind>()
    return buildList {
        for(list in lists)list.entries.forEachIndexed { i,item->
            val kind=cache.getOrPut(item){matcher.match(item).kind}
            if(kind!=ImportMatchKind.FOUND)add(Unresolved(list.id,list.name,i,item.track,kind))
        }
    }
}

internal data class DiscoveryResults(val songs:List<Song>,val lists:List<ImportedPlaylist>,
                                    val pending:List<Unresolved>)
internal fun discover(query:String,index:LibraryIndex,lists:List<ImportedPlaylist>,pending:List<Unresolved>):DiscoveryResults {
    val terms=query.folded().split(Regex("\\s+")).filter { it.isNotBlank() }
    fun accepts(value:String):Boolean {
        if(terms.isEmpty())return true
        val haystack=value.folded()
        return terms.all { it in haystack }
    }
    return DiscoveryResults(
        index.songs.filter { !it.hidden && (!it.trashed || it.offline) &&
            accepts("${it.title} ${it.artist} ${it.album} ${it.fileName}") },
        lists.filter { accepts(it.name) },
        pending.filter { accepts("${it.playlist} ${it.track.label} ${it.track.artist} ${it.track.album} ${it.track.reference}") }
    )
}
