package app.ouvira

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class QueueEnvelopeTest {
    private val song=Song("g:conta@example.invalid:1","drive:conta@example.invalid:pasta",
        "Canção","Grupo","Disco","Privada","arquivo.mp3","audio/mpeg",duration=30000,remote="idPrivado")
    private val other=song.copy(id="b",title="Outra",remote="segundo")
    private val source=SavedSession("local","Viagem",0,Checkpoint(ids=listOf(song.id,"b",song.id),
        current=2,position=1200,shuffle=true,repeat=1))
    private val body get()=QueueEnvelope.from(source,LibraryIndex(listOf(song,other)))

    @Test fun roundTripKeepsOccurrencesButNoLocation(){
        val json=body.json()
        listOf("conta","Privada","arquivo.mp3","idPrivado","drive:").forEach { assertFalse(json.toString().contains(it)) }
        val parsed=QueueEnvelope.parse(json)
        assertNotEquals(parsed.items[0].id,parsed.items[2].id)
        val local=parsed.local(LibraryIndex(listOf(song.copy(id="new",title="Cancao"),other)))
        assertEquals(source.queue.copy(ids=listOf("new","b","new")),local.queue)
    }

    @Test fun missingAmbiguousOrHiddenNeverBecomesSilentReplacement(){
        val more=song.copy(id="c",remote="other")
        for(rows in listOf(listOf(song),listOf(song,more,other),listOf(song.copy(hidden=true),other),
            listOf(song.copy(duration=55000),other))) {
            assertThrows(IllegalArgumentException::class.java){body.local(LibraryIndex(rows))}
        }
    }

    @Test fun rejectsExtraFieldsReusedIdsAndIdentifiersInPlainText(){
        val doc=body.json()
        assertThrows(IllegalArgumentException::class.java){QueueEnvelope.parse(doc.put("url","private"))}
        val duplicate=body.json()
        val list=duplicate.getJSONArray("items")
        list.put(1,list.getJSONObject(0))
        assertThrows(IllegalArgumentException::class.java){QueueEnvelope.parse(duplicate)}
        listOf("user@example.invalid","content://path","/sdcard/private","C:\\Music","https://s.test","a\nb").forEach { name->
            assertThrows(IllegalArgumentException::class.java){body.copy(name=name)}
        }
        assertThrows(IllegalArgumentException::class.java){ QueueEnvelope.parse(body.json().put("current",4294967296L)) }
    }
}
