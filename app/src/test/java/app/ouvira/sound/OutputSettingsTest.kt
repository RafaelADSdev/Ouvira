package app.ouvira

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class OutputSettingsTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val profile=UUID.randomUUID().toString()
    private val base=Options(eqPreset=EqPreset.POP)
    private val route=identifyOutput(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,"Fones","aa:11")
    private val other=identifyOutput(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,"Fones","bb:22")

    @Test fun routeKeysAreStableAndDoNotStoreTheAddressOrDisplayName() {
        assertNotEquals(route.key,other.key)
        assertEquals(route.key,identifyOutput(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,"Outro nome","aa:11").key)
        assertFalse(route.key.contains("aa:11"))
        assertFalse(route.key.contains("Fones"))
        val store=OutputSettings(app,profile)
        store.route(route)
        store.separate(store.state.value,base,true)
        val serialized=app.getSharedPreferences("ouvira_sound_"+profile,Context.MODE_PRIVATE).all.toString()
        assertFalse(serialized.contains("aa:11"))
        assertFalse(serialized.contains("Fones"))
    }

    @Test fun outputTuningSurvivesReconnectionsAndCannotLeakAcrossProfiles() {
        val store=OutputSettings(app,profile)
        store.leveling(store.state.value,LevelMode.TRACK)
        store.route(route)
        store.separate(store.state.value,base,true)
        store.equalize(store.state.value,base,{it.copy(eqPreset=EqPreset.JAZZ)}){fail("should not change general EQ")}
        store.leveling(store.state.value,LevelMode.ALBUM)
        val first=store.state.value
        store.route(other)
        store.leveling(first,LevelMode.OFF)
        assertEquals(LevelMode.TRACK,store.state.value.mode)
        assertEquals(base,store.state.value.options(base))
        val reopened=OutputSettings(app,profile)
        reopened.route(route)
        assertEquals(first,reopened.state.value)
        assertEquals(EqPreset.JAZZ,first.options(base).eqPreset)
        val different=OutputSettings(app,profile+"2")
        different.route(route)
        assertEquals(LevelMode.OFF,different.state.value.mode)
        assertNull(different.state.value.tuning)
        reopened.separate(first,base,false)
        assertNull(reopened.state.value.tuning)
        assertEquals(LevelMode.TRACK,reopened.state.value.mode)
    }

    @Test fun manualSlotsKeepTheirOwnGainsUntilAutomaticIsSelected() {
        val store=OutputSettings(app,profile)
        store.select(manualSounds[0],base)
        store.equalize(store.state.value,base,{it.copy(eqPreset=EqPreset.CUSTOM,eq=listOf(12,-90))}){fail()}
        store.select(manualSounds[1],base)
        assertEquals(base,store.state.value.options(base))
        store.select(manualSounds[0],base)
        store.route(other)
        assertEquals(listOf(12,-90),store.state.value.options(base).eq)
        store.select(null,base)
        assertEquals(other,store.state.value.target)
        assertEquals(base,store.state.value.options(base))
    }

    @Test fun repeatingTheSameTrackKeepsItsAttenuationWithoutNewMetadata() {
        val service=org.robolectric.Robolectric.buildService(MusicService::class.java).create()
        try {
            val tags=LevelTags(trackGain=-8f)
            app.playback.levelTags.value=tags
            val item=androidx.media3.common.MediaItem.Builder().setMediaId("repeat").build()
            service.get().onMediaItemTransition(item,androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
            assertEquals(tags,app.playback.levelTags.value)
            service.get().onMediaItemTransition(null,androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            assertEquals(LevelTags(),app.playback.levelTags.value)
        } finally { service.destroy() }
    }

    @Test fun independentCrossfadeLevelsNeverExceedTheFamilyLimit() {
        val max=0.35f
        val lead=LevelTags(trackGain=-6f).gain(LevelMode.TRACK)
        val next=LevelTags(trackGain=8f).gain(LevelMode.TRACK)
        for(step in 0..100) {
            val blend=step/100f
            val sum=mixLevel(max,lead,1f-blend)+mixLevel(max,next,blend)
            assertTrue(sum in 0f..max+0.00001f)
        }
        assertEquals(0f,mixLevel(0f,1f),0f)
        assertEquals(0f,mixLevel(Float.NaN,1f),0f)
        assertEquals(max,mixLevel(max,Float.NaN),0f)
        assertEquals(max,mixLevel(max,3f),0f)
        assertEquals(max,mixLevel(max,LevelTags(trackGain=-6f).gain(LevelMode.OFF)),0f)
    }
}
