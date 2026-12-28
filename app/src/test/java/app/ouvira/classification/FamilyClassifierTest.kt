package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class FamilyClassifierTest {
    private fun song(id:String,title:String="unico$id",artist:String="Artista desconhecido",album:String="Sem álbum")=
        Song(id,"manual",title,artist,album,"Pasta","$id.mp3","audio/mpeg",added=1)
    private fun group(prefix:String,size:Int,artist:String="Artista desconhecido",word:String="")=
        List(size) { song("$prefix$it","$word unico$prefix$it".trim(),artist) }
    private fun classifier(no:List<Song>,yes:List<Song>)=
        FamilyClassifier(no+yes,yes.map { it.id }.toSet(),no.map { it.id }.toSet())

    @Test fun explainsBothKindsOfSuggestionWithoutDeciding() {
        val model=classifier(group("b",3,"Banda Um"),group("a",3,"Banda Dois"))
        val block=model.suggest(song("x",artist="BANDA UM"))!!
        assertTrue(block.startsWith("Sugestão: avaliar o bloqueio."))
        assertTrue(block.contains("o artista “BANDA UM” aparece em 3 de 3 exemplos bloqueados e em 0 de 3 aprovados"))
        assertTrue(block.contains("pode errar"))
        assertTrue(block.contains("Nada foi alterado; a decisão é sua."))
        assertTrue(model.suggest(song("y",artist="Banda Dois"))!!.startsWith("Sugestão: avaliar a aprovação."))
    }

    @Test fun needsEnoughExamplesOfBothDecisions() {
        val candidate=song("x",artist="Banda Um")
        assertNull(FamilyClassifier(emptyList(),emptySet(),emptySet()).suggest(candidate))
        assertNull(classifier(group("b",20,"Banda Um"),emptyList()).suggest(candidate))
        assertNull(classifier(group("b",20,"Banda Um"),group("a",2)).suggest(candidate))
        assertNull(classifier(group("b",2,"Banda Um"),group("a",20)).suggest(candidate))
        assertNull(FamilyClassifier(listOf(candidate),setOf("fora1","fora2","fora3"),
            setOf("fora4","fora5","fora6")).suggest(candidate))
    }

    @Test fun abstainsForUnknownOrRareTermsEvenWhenApprovalsDominate() {
        val rare=group("r",2,"Banda Rara")
        val model=classifier(group("b",3)+rare,group("a",100,"Banda Dois"))
        assertNull(model.suggest(song("x",artist="Banda Nova")))
        assertNull(model.suggest(song("y",artist="Banda Rara")))
        assertNull(model.suggest(song("z",title="unicoa1")))
    }

    @Test fun mixedDecisionsAboutAnArtistCancelOut() {
        val model=classifier(group("b",5,"Banda Um"),group("a",5,"Banda Um"))
        assertNull(model.suggest(song("x",artist="Banda Um")))
    }

    @Test fun oneRepeatedWordNeedsMoreEvidenceThanAnArtist() {
        val candidate=song("x","Terror novo")
        assertNull(classifier(group("b",3,word="terror"),group("a",3)).suggest(candidate))
        assertTrue(classifier(group("b",4,word="terror"),group("a",4)).suggest(candidate)!!
            .contains("a palavra “Terror”"))
    }

    @Test fun wordsMatchWholeAndIgnoreAccents() {
        val model=classifier(group("b",4,word="coracao"),group("a",4))
        assertTrue(model.suggest(song("x","CORAÇÃO"))!!.contains("“CORAÇÃO”"))
        assertTrue(model.suggest(song("y","Corac\u0327a\u0303o"))!!.contains("“Coração”"))
        assertNull(model.suggest(song("z","coracaozinho")))
    }

    @Test fun albumWordsCountAsEvidence() {
        val no=List(4) { song("b$it",album="Tempestade $it") }
        assertNotNull(classifier(no,group("a",4)).suggest(song("x",album="Tempestade 9")))
    }

    @Test fun commonWordsNumbersAndMissingTagsAreNotEvidence() {
        val no=List(8) { song("b$it","Faixa 2024 ao vivo unicob$it","Google Drive") }
        val model=classifier(no,group("a",8,"Banda Dois"))
        assertNull(model.suggest(song("x","Faixa 2024 ao vivo","Google Drive")))
        assertNull(model.suggest(song("y")))
        assertNull(model.suggest(song("z","","","")))
    }

    @Test fun copiesOfOneRecordingAreASingleExample() {
        val copies=List(10) { song("b$it","Terror","Banda Um") }
        assertNull(classifier(copies,group("a",5)).suggest(song("x",artist="Banda Um")))
    }

    @Test fun contradictoryDecisionsDoNotTrain() {
        val no=group("b",3,"Banda Um")
        val yes=group("a",3,"Banda Dois")
        val ids=no.map { it.id }.toSet()
        assertNull(FamilyClassifier(no+yes,yes.map { it.id }.toSet()+"b0",ids).suggest(song("x",artist="Banda Um")))
        val opposite=no[0].copy(id="copia")
        assertNull(classifier(no,yes+opposite).suggest(song("x",artist="Banda Um")))
    }

    @Test fun neverRevisitsManualDecisions() {
        val no=group("b",3,"Banda Um")
        val yes=group("a",3,"Banda Dois")
        val model=classifier(no,yes)
        (no+yes).forEach { assertNull(model.suggest(it)) }
    }

    @Test fun explanationDoesNotRevealOtherSongsOrFileData() {
        val no=List(3) { song("segredo-id$it","titulosecreto$it","Banda Um","Album Reservado")
            .copy(folder="PastaPrivada",fileName="arquivo-privado.mp3",source="drive:pessoa@example.invalid:pasta") }
        val text=classifier(no,group("a",3)).suggest(song("x",artist="Banda Um"))!!
        listOf("segredo","titulosecreto","Reservado","PastaPrivada","arquivo-privado","example.invalid")
            .forEach { assertFalse(text.contains(it,ignoreCase=true)) }
    }

    @Test fun foldersFilesAndSourcesAreNotEvidence() {
        val no=group("b",5).map { it.copy(folder="Proibidas",fileName="Proibidas.mp3",source="Proibidas") }
        val candidate=song("x").copy(folder="Proibidas",fileName="Proibidas.mp3",source="Proibidas")
        assertNull(classifier(no,group("a",5)).suggest(candidate))
    }

    @Test fun trainingIsASnapshotAndProfilesStaySeparate() {
        val no=group("b",3,"Banda Um")
        val yes=group("a",3,"Banda Dois")
        val songs=(no+yes).toMutableList()
        val allowed=yes.map { it.id }.toMutableSet()
        val blocked=no.map { it.id }.toMutableSet()
        val model=FamilyClassifier(songs,allowed,blocked)
        val candidate=song("x",artist="Banda Um")
        val before=model.suggest(candidate)
        assertNotNull(before)
        songs.clear(); allowed.clear(); blocked.clear()
        assertEquals(before,model.suggest(candidate))
        assertNull(model.suggest(no[0]))
        assertTrue(classifier(yes,no).suggest(candidate)!!.startsWith("Sugestão: avaliar a aprovação."))
    }
}
