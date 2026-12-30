package app.ouvira

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SoundOutput(val key:String,val label:String)
internal val manualSounds=listOf(
    SoundOutput("headphones","Fones"), SoundOutput("car","Carro"), SoundOutput("speaker","Caixa de som")
)

internal data class OutputTuning(val preset:EqPreset,val levels:List<Int>,val mode:LevelMode) {
    fun applyTo(base:Options)=base.copy(eqPreset=preset,eq=levels)
    fun encode()=listOf(preset.name,mode.name,levels.joinToString(",")).joinToString("|")
    companion object {
        fun decode(raw:String?):OutputTuning? {
            val parts=raw?.split('|') ?: return null
            if(parts.size!=3) return null
            val preset=EqPreset.entries.find { it.name==parts[0] } ?: return null
            val mode=LevelMode.entries.find { it.name==parts[1] } ?: return null
            val levels=if(parts[2].isEmpty()) emptyList() else parts[2].split(',').map {
                it.toIntOrNull()?.coerceIn(-3000,3000) ?: return null
            }
            return OutputTuning(preset,levels,mode)
        }
    }
}

internal data class SoundSelection(
    val device:SoundOutput?=null,
    val manual:SoundOutput?=null,
    val general:LevelMode=LevelMode.OFF,
    val tuning:OutputTuning?=null
) {
    val target get()=manual ?: device
    val mode get()=tuning?.mode ?: general
    fun options(base:Options)=tuning?.applyTo(base) ?: base
}

// Each entry stores only a preset, gains and leveling mode, never a device name or address.
internal class OutputSettings(context:Context,profileId:String) {
    private val prefs=context.getSharedPreferences("ouvira_sound_"+profileId,Context.MODE_PRIVATE)
    private fun selection(device:SoundOutput?):SoundSelection {
        val manual=manualSounds.find { it.key==prefs.getString("manual",null) }
        val key=(manual ?: device)?.key
        val general=LevelMode.entries.find { it.name==prefs.getString("general",null) } ?: LevelMode.OFF
        return SoundSelection(device,manual,general,key?.let { OutputTuning.decode(prefs.getString(it,null)) })
    }
    private val mutable=MutableStateFlow(selection(null))
    val state=mutable.asStateFlow()

    fun route(device:SoundOutput?) {
        if(device!=mutable.value.device) mutable.value=selection(device)
    }
    private fun refresh(){ mutable.value=selection(mutable.value.device) }
    fun portableSound()=PortableSound(mutable.value.general,manualSounds.map {
        OutputTuning.decode(prefs.getString(it.key,null))
    })
    fun restoreSound(sound:PortableSound) {
        prefs.edit(commit=true) {
            putString("general",sound.general.name)
            manualSounds.zip(sound.tunings).forEach { (output,tuning) ->
                if(tuning!=null) putString(output.key,tuning.encode())
            }
        }
        refresh()
    }
    private fun save(key:String,tuning:OutputTuning) {
        prefs.edit { putString(key,tuning.encode()) }
        refresh()
    }
    fun select(manual:SoundOutput?,base:Options) {
        require(manual==null || manual in manualSounds)
        prefs.edit {
            putString("manual",manual?.key)
            if(manual!=null && !prefs.contains(manual.key))
                putString(manual.key,OutputTuning(base.eqPreset,base.eq,mutable.value.general).encode())
        }
        refresh()
    }
    fun separate(expected:SoundSelection,base:Options,enabled:Boolean) {
        val key=expected.device?.key ?: return
        if(expected!=mutable.value || expected.manual!=null) return
        if(enabled) save(key,OutputTuning(base.eqPreset,base.eq,expected.general))
        else {
            prefs.edit { remove(key) }
            refresh()
        }
    }
    fun leveling(expected:SoundSelection,mode:LevelMode) {
        if(expected!=mutable.value)return
        val current=expected.tuning
        if(current!=null) save(requireNotNull(expected.target).key,current.copy(mode=mode))
        else {
            prefs.edit { putString("general",mode.name) }
            refresh()
        }
    }
    fun equalize(expected:SoundSelection,base:Options,change:(Options)->Options,general:((Options)->Options)->Unit) {
        if(expected!=mutable.value)return
        val local=expected.tuning ?: return general(change)
        val changed=change(local.applyTo(base))
        save(requireNotNull(expected.target).key,local.copy(preset=changed.eqPreset,levels=changed.eq))
    }
}

// Scale each player independently. No processing changes the system volume.
internal fun mixLevel(capped:Float,gain:Float,weight:Float=1f):Float {
    if(!capped.isFinite() || !weight.isFinite())return 0f
    return capped.coerceIn(0f,1f)*(if(gain.isFinite())gain.coerceIn(0f,1f) else 1f)*weight.coerceIn(0f,1f)
}
