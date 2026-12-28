@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.mp3.Mp3InfoReplayGain
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

internal enum class LevelMode { OFF, TRACK, ALBUM }

/** Gains in dB relative to the ReplayGain 2.0 reference (-18 LUFS). Peaks are linear, 1.0 is full scale. */
internal data class LevelTags(
    val trackGain:Float?=null,
    val trackPeak:Float?=null,
    val albumGain:Float?=null,
    val albumPeak:Float?=null
)

// RFC 7845, section 5.2.1: R128_* tags are Q7.8 integers relative to -23 LUFS and belong to Opus only.
// https://www.rfc-editor.org/rfc/rfc7845#section-5.2.1
// ReplayGain 2.0 uses -18 LUFS, hence the 5 dB offset. The decoder applies the Opus header gain itself.
private const val R128_OFFSET=5f
// Anything beyond these limits is a broken tag, not a real measurement.
private const val MAX_GAIN=60f
private const val MAX_PEAK=16f
// Below this the summary would read "0,0 dB".
private const val AUDIBLE_DB=.05f

private val gainText=Regex("""([+-]?(?:\d+(?:[.,]\d*)?|[.,]\d+))\s*(?:dB)?""",RegexOption.IGNORE_CASE)
private val peakText=Regex("""\+?(?:\d+(?:[.,]\d*)?|[.,]\d+)(?:e[+-]?\d+)?""",RegexOption.IGNORE_CASE)
private val q78Text=Regex("""[+-]?\d{1,5}""")

private fun Float?.validGain()=this?.takeIf { it.isFinite() && it in -MAX_GAIN..MAX_GAIN }
private fun Float?.validPeak()=this?.takeIf { it.isFinite() && it>0f && it<=MAX_PEAK }

private fun parseGain(text:String)=gainText.matchEntire(text.trim())?.groupValues?.get(1)
    ?.replace(',','.')?.toFloatOrNull().validGain()
private fun parsePeak(text:String)=text.trim().takeIf(peakText::matches)?.replace(',','.')?.toFloatOrNull().validPeak()
private fun parseR128(text:String)=text.trim().takeIf(q78Text::matches)?.toIntOrNull()
    ?.takeIf { it in Short.MIN_VALUE..Short.MAX_VALUE }?.let { it/256f+R128_OFFSET }.validGain()

/** Reads the tags of the audio track that is actually selected for playback. */
internal fun readLevelTags(tracks:Tracks):LevelTags {
    for(group in tracks.groups) {
        if(group.type!=C.TRACK_TYPE_AUDIO)continue
        for(i in 0 until group.length)if(group.isTrackSelected(i))return readLevelTags(group.getTrackFormat(i))
    }
    return LevelTags()
}

private fun readLevelTags(format:Format):LevelTags {
    val metadata=format.metadata ?: return LevelTags()
    val texts=mutableMapOf<String,MutableList<String>>()
    var header=LevelTags()
    for(i in 0 until metadata.length()) {
        val entry=metadata[i]
        if(entry is Mp3InfoReplayGain)header=entry.levelTags()
        else entry.texts()?.let { (key,values)->
            texts.getOrPut(key.trim().uppercase(Locale.ROOT)) { mutableListOf() }+=values
        }
    }
    fun <T:Any> first(key:String,parse:(String)->T?)=texts[key]?.firstNotNullOfOrNull(parse)
    val opus=format.sampleMimeType==MimeTypes.AUDIO_OPUS
    fun gain(scope:String)=(if(opus)first("R128_${scope}_GAIN",::parseR128) else null)
        ?: first("REPLAYGAIN_${scope}_GAIN",::parseGain)
    return LevelTags(
        gain("TRACK") ?: header.trackGain,
        first("REPLAYGAIN_TRACK_PEAK",::parsePeak) ?: header.trackPeak,
        gain("ALBUM") ?: header.albumGain,
        first("REPLAYGAIN_ALBUM_PEAK",::parsePeak)
    )
}

private fun Metadata.Entry.texts():Pair<String,List<String>>?=when(this) {
    is TextInformationFrame->description?.takeIf { id=="TXXX" }?.let { it to values }
    is VorbisComment->key to listOf(value)
    // MP4 "----" atoms, such as com.apple.iTunes:replaygain_track_gain.
    is InternalFrame->description to listOf(text)
    else->null
}

/** Fallback for MP3 files that only carry the LAME header. Fields without an originator were never measured. */
private fun Mp3InfoReplayGain.levelTags():LevelTags {
    fun gain(name:Int)=listOfNotNull(field1,field2).firstOrNull {
        it.name==name && it.originator!=Mp3InfoReplayGain.GainField.ORIGINATOR_UNSET
    }?.gain.validGain()
    return LevelTags(
        trackGain=gain(Mp3InfoReplayGain.GainField.NAME_RADIO),
        trackPeak=peak.validPeak(),
        albumGain=gain(Mp3InfoReplayGain.GainField.NAME_AUDIOPHILE)
    )
}

private class Level(val gain:Float,val peak:Float?,val album:Boolean)

private fun LevelTags.level(mode:LevelMode):Level? {
    if(mode==LevelMode.OFF)return null
    if(mode==LevelMode.ALBUM)albumGain.validGain()?.let {
        return Level(it,albumPeak.validPeak() ?: trackPeak.validPeak(),true)
    }
    return trackGain.validGain()?.let { Level(it,trackPeak.validPeak(),false) }
}

/**
 * Multiplier in 0..1 for the volume already capped by the family limit. It only attenuates, so quiet
 * tracks stay as they are and the limit is never exceeded. Missing or invalid tags return 1.
 */
internal fun LevelTags.gain(mode:LevelMode):Float {
    val level=level(mode) ?: return 1f
    val wanted=10f.pow(level.gain/20f)
    return minOf(1f,wanted,1f/(level.peak ?: 1f))
}

/** Short explanation of what [gain] does to this track. */
internal fun LevelTags.summary(mode:LevelMode):String {
    if(mode==LevelMode.OFF)return "Volume uniforme desligado."
    val level=level(mode) ?: return "Esta faixa não informa o nível de volume. O volume original foi mantido."
    val cut=-20f*log10(gain(mode))
    val scope=if(level.album)"álbum" else "faixa"
    val fallback=if(mode==LevelMode.ALBUM && !level.album)" O álbum não informa o nível." else ""
    if(cut<AUDIBLE_DB)return "Volume original mantido pelo nível ${if(level.album)"do" else "da"} $scope.$fallback"
    val amount=String.format(Locale.forLanguageTag("pt-BR"),"%.1f",cut)
    return "Volume reduzido em $amount dB pelo nível ${if(level.album)"do" else "da"} $scope.$fallback"
}
