@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioTrack
import android.os.Build
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.lang.ref.WeakReference
import java.security.MessageDigest

internal fun identifyOutput(type:Int,name:String,address:String):SoundOutput {
    val kind=when(type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "Alto-falante"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Fones com fio"
        AudioDeviceInfo.TYPE_USB_HEADSET,AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_HDMI,AudioDeviceInfo.TYPE_HDMI_ARC,AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
        else -> "Saída de áudio"
    }
    val display=name.filterNot { it.isISOControl() }.trim().take(60)
    val stable=address.trim().takeUnless { it.isBlank() || it=="02:00:00:00:00:00" || it=="00:00:00:00:00:00" }
    val hash=MessageDigest.getInstance("SHA-256").digest("$type/${stable ?: display}".toByteArray())
    val key=hash.take(16).joinToString("") { "%02x".format(it) }
    return SoundOutput("route_$key",if(display.isEmpty() || kind==display) kind else "$kind • $display")
}

// Observe the track that actually renders music. A connected headset need not be the selected output.
// Media3 remains the sole owner of the AudioTrack, including its creation and release.
internal class PlayerOutput(context:Context):DefaultRenderersFactory(context) {
    @Volatile private var track=WeakReference<AudioTrack>(null)
    private var lastId:Int?=null
    private var last:SoundOutput?=null

    @Suppress("DEPRECATION")
    override fun buildAudioSink(context:Context,enableFloatOutput:Boolean,enableAudioOutputPlaybackParameters:Boolean):AudioSink =
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
            .setAudioTrackProvider { config,attributes,session,ctx->
                DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config,attributes,session,ctx).also {
                    track=WeakReference(it)
                }
            }.build()

    fun current():SoundOutput? {
        val device=runCatching { track.get()?.routedDevice }.getOrNull()
        if(device==null) { lastId=null; last=null; return null }
        if(lastId!=device.id) {
            val name=runCatching { device.productName?.toString() }.getOrNull().orEmpty()
            val address=if(Build.VERSION.SDK_INT>=28) runCatching { device.address }.getOrNull().orEmpty() else ""
            last=identifyOutput(device.type,name,address)
            lastId=device.id
        }
        return last
    }
}
