package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class EqPresetTest {
    private val bands=listOf(60,230,910,3600,14000)
    private val range=-1500..1500
    private fun Options.levels()=eqLevels(bands,range)

    @Test fun standardAndGenreCurves() {
        assertEquals(List(5){0},Options().levels())
        assertEquals(listOf(500,300,-100,300,500),Options(eqPreset=EqPreset.ROCK).levels())
        assertEquals(listOf(-100,200,500,100,-200),Options(eqPreset=EqPreset.POP).levels())
        assertEquals(8,EqPreset.entries.map { Options(eqPreset=it).levels() }.distinct().count { it.any { n->n!=0 } })
    }

    @Test fun customSurvivesSwitchAndReset() {
        val custom=Options(eqPreset=EqPreset.ROCK).adjustBand(bands,range,0,733)
        assertEquals(EqPreset.CUSTOM,custom.eqPreset)
        val flat=custom.copy(eqPreset=EqPreset.JAZZ).copy(eqPreset=EqPreset.FLAT)
        assertTrue(flat.levels().all { it==0 })
        assertEquals(listOf(733,300,-100,300,500),flat.copy(eqPreset=EqPreset.CUSTOM).levels())
    }

    @Test fun differentHardwareAndLegacySettings() {
        assertEquals(listOf(200,-100,0,0,0),Options(eq=listOf(200,-100)).levels())
        assertTrue(EqPreset.ROCK.gain(120) in 301..499)
        assertEquals(listOf(250,-100,250),Options(eqPreset=EqPreset.ROCK)
            .eqLevels(listOf(30,910,20000),-250..250))
    }
}
