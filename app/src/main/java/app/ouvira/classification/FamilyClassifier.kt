package app.ouvira

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.ln

/**
 * Sugere uma revisão a partir das decisões manuais de um único perfil.
 *
 * Bayes ingênuo com presença de termos, treinado uma vez no construtor e só em memória. Usa apenas
 * título, artista e álbum. O resultado é um texto: nunca autoriza nem bloqueia uma música.
 * Depois de construído é imutável e pode ser consultado por várias threads. Quando as decisões
 * mudarem, crie outra instância fora da thread principal.
 */
internal class FamilyClassifier(songs:List<Song>, allowed:Set<String>, blocked:Set<String>) {
    private class Evidence(val blocked:IntArray, val allowed:IntArray, val weight:Double)
    private class Match(val term:Term, val evidence:Evidence)

    private val decided:Set<String> = HashSet<String>(allowed).apply { addAll(blocked) }
    private val evidence:Map<String,Evidence>
    private val blockedExamples:Int
    private val allowedExamples:Int

    init {
        // Cópias da mesma faixa valem um exemplo. Decisões contraditórias não ensinam nada.
        val blockedSongs=LinkedHashMap<Triple<String,String,String>,Song>()
        val allowedSongs=LinkedHashMap<Triple<String,String,String>,Song>()
        for(song in songs) {
            if(song.id !in decided) continue
            val key=Triple(song.title.folded(),song.artist.folded(),song.album.folded())
            if(song.id in blocked) blockedSongs.putIfAbsent(key,song)
            if(song.id in allowed) allowedSongs.putIfAbsent(key,song)
        }
        val contradictions=blockedSongs.keys.intersect(allowedSongs.keys)
        val no=blockedSongs.filterKeys { it !in contradictions }.values.map { it.terms() }.filter { it.isNotEmpty() }
        val yes=allowedSongs.filterKeys { it !in contradictions }.values.map { it.terms() }.filter { it.isNotEmpty() }
        blockedExamples=no.size
        allowedExamples=yes.size
        evidence=if(minOf(no.size,yes.size)<MIN_EXAMPLES) emptyMap() else train(no,yes)
    }

    /** Texto pronto para exibir, ou null se a música já foi decidida ou se faltam indícios. */
    fun suggest(song:Song):String? {
        if(evidence.isEmpty() || song.id in decided) return null
        val known=song.terms().mapNotNull { term -> evidence[term.key]?.let { Match(term,it) } }
        // Palavras do mesmo álbum costumam aparecer juntas; o limite evita contar o mesmo indício demais.
        val used=known.filter { it.term.artist }+
            known.filterNot { it.term.artist }.sortedByDescending { abs(it.evidence.weight) }.take(MAX_WORDS)
        val score=used.sumOf { it.evidence.weight }
        if(abs(score)<MIN_SCORE) return null

        val block=score>0
        fun examples(match:Match)=if(block) match.evidence.blocked else match.evidence.allowed
        val support=used.filter { it.evidence.weight>0==block && examples(it).size>=2 }
        val supporting=HashSet<Int>()
        support.forEach { match -> supporting.addAll(examples(match).asIterable()) }
        val needed=if(support.size==1 && !support.single().term.artist) MIN_SINGLE_WORD else MIN_EXAMPLES
        if(supporting.size<needed) return null

        val reasons=support.sortedByDescending { abs(it.evidence.weight) }.take(MAX_REASONS).joinToString("; ") {
            val kind=if(it.term.artist) "o artista" else "a palavra"
            "$kind “${it.term.label}” aparece em ${it.evidence.blocked.size} de $blockedExamples exemplos " +
                "bloqueados e em ${it.evidence.allowed.size} de $allowedExamples aprovados"
        }
        val action=if(block) "avaliar o bloqueio" else "avaliar a aprovação"
        return "Sugestão: $action. Motivo: $reasons. A sugestão compara só título, artista e álbum com as " +
            "decisões deste perfil, não analisa a letra nem o áudio e pode errar. Nada foi alterado; a decisão é sua."
    }

    private fun train(no:List<Set<Term>>, yes:List<Set<Term>>):Map<String,Evidence> {
        val blockedBy=positions(no)
        val allowedBy=positions(yes)
        // A suavização acompanha o tamanho de cada grupo. Assim, ter muitas aprovações e poucos
        // bloqueios não faz um termo pender para o grupo em que ele é menos frequente.
        val smoothing=1.0/minOf(no.size,yes.size)
        val result=HashMap<String,Evidence>()
        for(key in blockedBy.keys+allowedBy.keys) {
            val b=blockedBy[key].orEmpty()
            val a=allowedBy[key].orEmpty()
            if(b.size+a.size<2) continue
            val weight=ln((b.size.toDouble()/no.size+smoothing)/(a.size.toDouble()/yes.size+smoothing))
            result[key]=Evidence(b.toIntArray(),a.toIntArray(),weight)
        }
        return result
    }

    private fun positions(examples:List<Set<Term>>):Map<String,List<Int>> {
        val result=HashMap<String,MutableList<Int>>()
        examples.forEachIndexed { index,terms ->
            terms.forEach { result.getOrPut(it.key) { mutableListOf() }.add(index) }
        }
        return result
    }

    private companion object {
        const val MIN_EXAMPLES=3
        const val MIN_SINGLE_WORD=4
        const val MAX_WORDS=3
        const val MAX_REASONS=2
        val MIN_SCORE=ln(3.0)
    }
}

/** A igualdade usa só a chave; o rótulo preserva a grafia da música consultada. */
private class Term(val key:String, val label:String, val artist:Boolean) {
    override fun equals(other:Any?)=other is Term && key==other.key
    override fun hashCode()=key.hashCode()
}

private val wordPattern=Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*")
private val guestPattern=Regex("\\s*;\\s*|\\s+[(\\[]?(?:feat|ft)\\.?\\s+",RegexOption.IGNORE_CASE)
private val invisiblePattern=Regex("[\\p{C}\\s]+")
private val missingArtists=setOf("artista desconhecido","google drive","unknown artist","<unknown>","unknown",
    "desconhecido","varios artistas","various artists","various")
private val missingAlbums=setOf("sem album","unknown album","<unknown>","unknown","album desconhecido")

// Palavras comuns e marcas de versão ou arquivo, já sem acentos.
private val ignoredWords=("para por com sem dos das nos nas uma uns umas que nao mais meu minha seu sua " +
    "ele ela eles elas voce como quando onde esta este isso the and for with without you your " +
    "from this that are was not los las una del con " +
    "feat remix mix live vivo version versao edit radio original official oficial video clipe audio lyric " +
    "lyrics letra remaster remastered remasterizado remasterizada deluxe bonus track faixa parte part disc " +
    "disco vol volume album single musica music song karaoke instrumental acoustic acustico cover mp3 flac " +
    "wav m4a kbps artista desconhecido desconhecida unknown").split(' ').toSet()

private fun Song.terms():Set<Term> {
    val result=LinkedHashSet<Term>()
    if(artist.folded() !in missingArtists) artist.split(guestPattern).forEach { name ->
        val clean=name.replace(invisiblePattern," ").trim()
        // Em "Fulano (feat. Beltrano)", a divisão deixa um fechamento sobrando.
        val label=if(clean.any { it in "([" }) clean else clean.trimEnd(')',']').trim()
        val key=label.folded()
        if(key.any(Char::isLetterOrDigit) && key !in missingArtists) result.add(Term("a:$key",label.short(),true))
    }
    val text=if(album.folded() in missingAlbums) title else "$title $album"
    val words=wordPattern.findAll(Normalizer.normalize(text,Normalizer.Form.NFC)).map { it.value }.toList()
    if(words.isEmpty()) return result
    val keys=words.joinToString("\n").folded().split('\n')
    words.zip(keys).forEach { (word,key) ->
        // Escritas não latinas têm palavras curtas com significado.
        val enough=key.length>=3 || key.length==2 && key.any { it.code>0x24f }
        if(enough && key.any(Char::isLetter) && key !in ignoredWords) result.add(Term("w:$key",word.short(),false))
    }
    return result
}

private fun String.short()=if(length<=60) this else take(59).dropLastWhile(Char::isHighSurrogate)+"…"
