@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.app.Application
import androidx.media3.common.*
import androidx.media3.extractor.VorbisUtil
import androidx.media3.extractor.metadata.id3.Id3Decoder
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.mp3.Mp3InfoReplayGain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import kotlin.math.pow

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class LevelingTest {
    private fun format(mime:String,metadata:Metadata?)=Format.Builder().setSampleMimeType(mime).setMetadata(metadata).build()
    private fun group(vararg formats:Format,selected:Int?=0)=Tracks.Group(TrackGroup(*formats),false,
        IntArray(formats.size) { C.FORMAT_HANDLED },BooleanArray(formats.size) { it==selected })
    private fun read(mime:String,metadata:Metadata?)=readLevelTags(Tracks(listOf(group(format(mime,metadata)))))
    private fun vorbis(vararg comments:String,mime:String=MimeTypes.AUDIO_FLAC)=
        read(mime,VorbisUtil.parseVorbisComments(comments.toList()))
    private fun opus(vararg comments:String)=vorbis(*comments,mime=MimeTypes.AUDIO_OPUS)
    private fun lame(peak:Float,first:Int,second:Int)=requireNotNull(Mp3InfoReplayGain.parse(peak,first,second))
    private fun field(name:Int,originator:Int,tenths:Int)=
        (name shl 13) or (originator shl 10) or (if(tenths<0)512 else 0) or kotlin.math.abs(tenths)

    /** ID3v2.3 bytes with Latin-1 TXXX frames, decoded by the same Media3 class used in playback. */
    private fun id3(vararg tags:Pair<String,String>):Metadata {
        val body=ByteArrayOutputStream()
        for((key,value) in tags) {
            val data=byteArrayOf(0)+key.toByteArray(Charsets.ISO_8859_1)+byteArrayOf(0)+value.toByteArray(Charsets.ISO_8859_1)
            body.write("TXXX".toByteArray())
            body.write(byteArrayOf(0,0,(data.size shr 8).toByte(),data.size.toByte(),0,0))
            body.write(data)
        }
        val size=body.size()
        val header="ID3".toByteArray()+byteArrayOf(3,0,0,0,0,(size shr 7).toByte(),(size and 127).toByte())
        val bytes=header+body.toByteArray()
        return requireNotNull(Id3Decoder().decode(bytes,bytes.size))
    }

    @Test fun readsId3() {
        val tags=read(MimeTypes.AUDIO_MPEG,id3("replaygain_track_gain" to "-6.50 dB","REPLAYGAIN_TRACK_PEAK" to "0.988",
            "Replaygain_Album_Gain" to "-8.25 dB","replaygain_album_peak" to "1.1","other" to "-20 dB"))
        assertEquals(LevelTags(-6.5f,.988f,-8.25f,1.1f),tags)
    }

    @Test fun readsVorbisAndMp4() {
        assertEquals(LevelTags(-3f,.5f,2f,.9f),vorbis("replaygain_track_gain=-3 dB","REPLAYGAIN_TRACK_PEAK=0.5",
            "REPLAYGAIN_ALBUM_GAIN=+2.0dB","REPLAYGAIN_ALBUM_PEAK=.9"))
        assertEquals(LevelTags(trackGain=-4.5f),read(MimeTypes.AUDIO_AAC,
            Metadata(InternalFrame("com.apple.iTunes","replaygain_track_gain","-4.5 dB"))))
    }

    @Test fun onlyTxxxTextFramesCount() {
        assertEquals(LevelTags(),read(MimeTypes.AUDIO_MPEG,
            Metadata(TextInformationFrame("TIT2","replaygain_track_gain",listOf("-9 dB")))))
        assertEquals(LevelTags(),read(MimeTypes.AUDIO_MPEG,Metadata(TextInformationFrame("TXXX",null,listOf("-9 dB")))))
    }

    @Test fun lameHeaderIsAFallback() {
        val header=lame(.75f,field(1,3,-65),field(2,3,-80))
        assertEquals(LevelTags(-6.5f,.75f,-8f),read(MimeTypes.AUDIO_MPEG,Metadata(header)))
        val tagged=Metadata(header).copyWithAppendedEntriesFrom(id3("REPLAYGAIN_TRACK_GAIN" to "-2 dB"))
        assertEquals(LevelTags(-2f,.75f,-8f),read(MimeTypes.AUDIO_MPEG,tagged))
    }

    @Test fun lameFieldsWithoutMeasurementAreIgnored() {
        assertEquals(LevelTags(),read(MimeTypes.AUDIO_MPEG,Metadata(lame(0f,field(1,0,-65),field(3,3,-80)))))
        // Newer LAME stores the peak as fixed point, which reads as a denormal float.
        val fixed=lame(Float.fromBits(0x00800000),field(1,3,-60),0)
        assertEquals(10.0.pow(-.3),read(MimeTypes.AUDIO_MPEG,Metadata(fixed)).gain(LevelMode.TRACK).toDouble(),1e-5)
    }

    @Test fun opusR128UsesTheReplayGainReference() {
        assertEquals(LevelTags(trackGain=-573/256f+5f,albumGain=-5f),opus("R128_TRACK_GAIN=-573","R128_ALBUM_GAIN=-2560"))
        assertEquals(5f,opus("R128_TRACK_GAIN=0").trackGain)
        assertEquals(1f,opus("R128_TRACK_GAIN=0").gain(LevelMode.TRACK))
        // R128 wins over the tags that RFC 7845 discourages, which still serve as a fallback.
        assertEquals(-5f,opus("REPLAYGAIN_TRACK_GAIN=-1 dB","R128_TRACK_GAIN=-2560").trackGain)
        assertEquals(-1f,opus("REPLAYGAIN_TRACK_GAIN=-1 dB","R128_TRACK_GAIN=abc").trackGain)
    }

    @Test fun invalidR128IsNeutral() {
        for(text in listOf("","-2.5","-2560 dB","32768","-32769","-32768","999999999999","0x10"))
            assertNull(text,opus("R128_TRACK_GAIN=$text").trackGain)
        assertEquals(LevelTags(),vorbis("R128_TRACK_GAIN=-2560"))
    }

    @Test fun invalidTextIsNeutral() {
        for(text in listOf(""," ","dB","NaN","-Infinity","-inf dB","1e3","-6 LUFS","--6","-6.5.1","-6f","0x1p3","-61","+61","-"+"9".repeat(60))) {
            val tags=vorbis("REPLAYGAIN_TRACK_GAIN=$text")
            assertNull(text,tags.trackGain)
            assertEquals(1f,tags.gain(LevelMode.TRACK))
        }
        for(text in listOf("","0","0.000000","-1","NaN","Infinity","32768","1e99","0.9 dB"))
            assertNull(text,vorbis("REPLAYGAIN_TRACK_PEAK=$text").trackPeak)
    }

    @Test fun toleratesCommonWritingVariations() {
        for(text in listOf("-6.5","-6,5 dB"," -6.50 DB ","-6.5dB","-06.5 db"))
            assertEquals(text,-6.5f,vorbis("REPLAYGAIN_TRACK_GAIN=$text").trackGain)
        assertEquals(-3f,vorbis("REPLAYGAIN_TRACK_GAIN=broken","REPLAYGAIN_TRACK_GAIN=-3 dB").trackGain)
        assertEquals(1.05f,requireNotNull(vorbis("REPLAYGAIN_TRACK_PEAK=1.05e+0").trackPeak),1e-6f)
    }

    @Test fun onlyTheSelectedAudioTrackCounts() {
        fun tagged(gain:Int,mime:String=MimeTypes.AUDIO_FLAC)=
            format(mime,VorbisUtil.parseVorbisComments(listOf("REPLAYGAIN_TRACK_GAIN=$gain dB")))
        val video=group(tagged(-20,MimeTypes.VIDEO_H264))
        val unselected=group(tagged(-15),selected=null)
        val chosen=group(tagged(-10),tagged(-4),selected=1)
        assertEquals(-4f,readLevelTags(Tracks(listOf(video,unselected,chosen))).trackGain)
        assertEquals(LevelTags(),readLevelTags(Tracks(listOf(video,unselected))))
        assertEquals(LevelTags(),readLevelTags(Tracks.EMPTY))
        assertEquals(LevelTags(),read(MimeTypes.AUDIO_FLAC,null))
    }

    @Test fun modesAndAlbumFallback() {
        val tags=LevelTags(trackGain=-20f,albumGain=-6f)
        assertEquals(1f,tags.gain(LevelMode.OFF))
        assertEquals(.1f,tags.gain(LevelMode.TRACK),1e-6f)
        assertEquals(.501187f,tags.gain(LevelMode.ALBUM),1e-5f)
        assertEquals(.1f,tags.copy(albumGain=null).gain(LevelMode.ALBUM),1e-6f)
        assertEquals(1f,tags.copy(trackGain=null).gain(LevelMode.TRACK))
    }

    @Test fun peakOnlyReducesFurther() {
        assertEquals(.5f,LevelTags(3f,2f).gain(LevelMode.TRACK))
        assertEquals(.1f,LevelTags(-20f,2f).gain(LevelMode.TRACK),1e-6f)
        assertEquals(1f,LevelTags(12f,.1f).gain(LevelMode.TRACK))
        assertEquals(1f,LevelTags(trackPeak=2f).gain(LevelMode.TRACK))
        assertEquals(.8f,LevelTags(trackPeak=2f,albumGain=0f,albumPeak=1.25f).gain(LevelMode.ALBUM),1e-6f)
        assertEquals(.5f,LevelTags(trackPeak=2f,albumGain=0f).gain(LevelMode.ALBUM))
    }

    @Test fun gainIsAlwaysFiniteAndNeverRaisesTheFamilyLimit() {
        val values=listOf(null,Float.NaN,Float.NEGATIVE_INFINITY,Float.POSITIVE_INFINITY,-Float.MAX_VALUE,Float.MAX_VALUE,
            Float.MIN_VALUE,-60f,-1f,-0f,0f,1f,2f,60f)
        for(gain in values)for(peak in values)for(mode in LevelMode.entries) {
            val result=LevelTags(gain,peak,gain,peak).gain(mode)
            assertTrue("$gain $peak $mode",result.isFinite() && result>0f && result<=1f)
            for(limit in listOf(0f,.35f,1f))assertTrue(limit*result<=limit)
        }
    }

    @Test fun summaries() {
        val tags=LevelTags(trackGain=-6.54f,albumGain=-8f)
        assertEquals("Volume uniforme desligado.",tags.summary(LevelMode.OFF))
        assertEquals("Volume reduzido em 6,5 dB pelo nível da faixa.",tags.summary(LevelMode.TRACK))
        assertEquals("Volume reduzido em 8,0 dB pelo nível do álbum.",tags.summary(LevelMode.ALBUM))
        assertEquals("Volume reduzido em 6,5 dB pelo nível da faixa. O álbum não informa o nível.",
            tags.copy(albumGain=null).summary(LevelMode.ALBUM))
        assertEquals("Volume original mantido pelo nível da faixa.",LevelTags(4f).summary(LevelMode.TRACK))
        assertEquals("Volume reduzido em 6,0 dB pelo nível da faixa.",LevelTags(4f,2f).summary(LevelMode.TRACK))
        assertEquals("Esta faixa não informa o nível de volume. O volume original foi mantido.",
            LevelTags().summary(LevelMode.TRACK))
        assertEquals(LevelTags().summary(LevelMode.TRACK),LevelTags(Float.NaN).summary(LevelMode.ALBUM))
    }
}
