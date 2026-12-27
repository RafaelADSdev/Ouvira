package app.ouvira

import kotlin.math.ln
import kotlin.math.roundToInt

// Five-band gains in dB, based on Android Open Source Project LVM kSoftPresets
// (frameworks/av/media/libeffects/lvm/wrapper/Aidl/BundleTypes.h, Apache 2.0).
private val centers = listOf(60, 230, 910, 3600, 14000)

enum class EqPreset(val label:String, private vararg val gains:Int) {
    FLAT("Padrão"),
    CUSTOM("Personalizado"),
    ROCK("Rock", 5, 3, -1, 3, 5),
    POP("Pop", -1, 2, 5, 1, -2),
    JAZZ("Jazz", 4, 2, -2, 2, 5),
    HIP_HOP("Hip Hop", 5, 3, 0, 1, 3),
    DANCE("Dance", 6, 0, 2, 4, 1),
    CLASSICAL("Clássica", 5, 3, -2, 4, 4),
    METAL("Heavy Metal", 4, 1, 9, 3, 0),
    FOLK("Folk", 3, 0, 0, 2, -1);

    // Other devices may use different band centers. Interpolate on a log frequency scale.
    fun gain(hz:Int):Int {
        if(gains.isEmpty()) return 0
        val hi=centers.indexOfFirst { it>=hz }
        if(hi<0) return gains.last()*100
        if(hi==0 || centers[hi]==hz) return gains[hi]*100
        val low=centers[hi-1].toDouble()
        val ratio=ln(hz/low)/ln(centers[hi]/low)
        return ((gains[hi-1]+ratio*(gains[hi]-gains[hi-1]))*100).roundToInt()
    }
}

fun Options.eqLevels(bands:List<Int>,range:IntRange)=bands.mapIndexed { i,hz->
    val gain=if(eqPreset==EqPreset.CUSTOM) eq.getOrNull(i) ?: 0 else eqPreset.gain(hz)
    gain.coerceIn(range)
}

fun Options.adjustBand(bands:List<Int>,range:IntRange,index:Int,value:Int):Options {
    val levels=eqLevels(bands,range).toMutableList()
    levels[index]=value.coerceIn(range)
    return copy(eqPreset=EqPreset.CUSTOM,eq=levels)
}
