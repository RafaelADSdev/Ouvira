package app.ouvira

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

@Entity(tableName="songs", indices=[Index("source"), Index("local")])
data class Song(
    @PrimaryKey val id:String, val source:String, val title:String, val artist:String,
    val album:String, val folder:String, val fileName:String, val mime:String,
    val duration:Long = 0, val art:String = "", val lyrics:String = "",
    val local:String = "", val remote:String = "", val revision:String = "",
    val bytes:Long = -1, val added:Long = System.currentTimeMillis(),
    val favorite:Boolean = false, val count:Int = 0, val played:Long = 0,
    val savedRevision:String = "", val trashed:Boolean = false, val managed:Boolean = false,
    val hidden:Boolean = false, val checksum:Long = -1,
    val originalTitle:String? = null, val originalArtist:String? = null, val originalAlbum:String? = null
) {
    val cloud get() = remote.isNotBlank()
    val offline get() = local.isNotEmpty()
    val fresh get() = offline && (!cloud || savedRevision == revision)
    @get:Ignore val searchText by lazy { "$title $artist $album $folder".folded() }
}
@Entity(tableName="sources")
data class Source(@PrimaryKey val id:String, val name:String, val driveId:String="", val auto:Boolean=false)
@Entity(tableName="mix")
data class Mix(@PrimaryKey val name:String, val ids:List<String> = emptyList())
/** One position of a downloaded playlist. [song] stays empty until that [video] is in the library. */
@Entity(tableName="playlist_slots",primaryKeys=["mix","position"],indices=[Index("video")])
data class PlaylistSlot(val mix:String,val position:Int,val video:String,val song:String="")
@Entity(tableName="checkpoint")
data class Checkpoint(@PrimaryKey val key:Int = 1, val ids:List<String>, val current:Int,
                      val position:Long, val shuffle:Boolean, val repeat:Int,
                      @ColumnInfo(defaultValue="''") val localOnlyIds:List<String> = emptyList())
@Entity(tableName="saved_sessions")
data class SavedSession(@PrimaryKey val id:String,val name:String,val savedAt:Long,
                        @Embedded val queue:Checkpoint)
@Entity(tableName="transfers")
data class Transfer(@PrimaryKey val id:String, val error:String="", val created:Long=System.currentTimeMillis())
data class TrackTime(val song:String,val total:Long)

class IdConverter {
    @TypeConverter fun ids(value:String) = value.split('\n').filter { it.isNotEmpty() }
    @TypeConverter fun packed(ids:List<String>) = ids.joinToString("\n")
}

@Dao
interface LibraryDao {
    @Query("SELECT * FROM personal_downloads WHERE state NOT IN ('done','canceled') ORDER BY created, id")
    fun personalQueue():Flow<List<PersonalDownload>>
    @Query("SELECT * FROM personal_downloads WHERE id=:id")
    suspend fun personalById(id:String):PersonalDownload?
    @Query("SELECT * FROM personal_downloads WHERE sourceKey=:sourceKey AND state!='canceled' ORDER BY created DESC LIMIT 1")
    suspend fun personalForSource(sourceKey:String):PersonalDownload?
    @Query("SELECT * FROM personal_downloads WHERE state='done' AND local!='' ORDER BY created")
    suspend fun completedPersonalFiles():List<PersonalDownload>
    @Query("SELECT * FROM personal_downloads WHERE state='done' AND local!='' AND bitrate>=0 ORDER BY created DESC, id")
    fun downloadedAudio():Flow<List<PersonalDownload>>
    @Query("""SELECT * FROM personal_downloads WHERE state IN ('queued','running','waiting','converting','checking')
        ORDER BY attempts, created, id LIMIT 1""")
    suspend fun nextPersonal():PersonalDownload?
    @Upsert suspend fun savePersonal(item:PersonalDownload)
    @Query("DELETE FROM personal_downloads WHERE id=:id")
    suspend fun forgetPersonal(id:String)
    @Query("SELECT * FROM listening") fun listening():Flow<List<Listening>>
    @Query("DELETE FROM listening") suspend fun clearListening()
    @Query("UPDATE listening SET ms=MAX(ms,:ms) WHERE song=:id AND day=:day AND hour=:hour")
    suspend fun mergeListening(id:String,day:Long,hour:Int,ms:Long)
    @Query("UPDATE songs SET count=MAX(count,:plays), played=MAX(played,:last) WHERE id=:id")
    suspend fun mergePlayback(id:String,plays:Int,last:Long)
    @Query("""SELECT song,SUM(ms) AS total FROM listening JOIN songs ON songs.id=song
        WHERE hidden=0 AND day BETWEEN :first AND :last GROUP BY song""")
    fun annualTimes(first:Long,last:Long):Flow<List<TrackTime>>
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun insertTime(row:Listening):Long
    @Query("UPDATE listening SET ms=ms+:delta WHERE song=:id AND day=:day AND hour=:hour")
    suspend fun addTime(id:String,day:Long,hour:Int,delta:Long)
    @Transaction suspend fun record(rows:List<Listening>) {
        for(row in rows) if(insertTime(row)==-1L) addTime(row.song,row.day,row.hour,row.ms)
    }
    @Query("SELECT * FROM songs WHERE hidden=0 ORDER BY title COLLATE NOCASE") fun watchRows():Flow<List<Song>>
    @Query("SELECT * FROM songs WHERE id=:id AND hidden=0 AND trashed=0") fun observeTrack(id:String):Flow<Song?>
    @Query("SELECT * FROM songs WHERE id=:id") suspend fun find(id:String):Song?
    @Query("SELECT * FROM songs WHERE source=:source") suspend fun from(source:String):List<Song>
    @Query("SELECT * FROM songs WHERE hidden=0") suspend fun visibleRows():List<Song>
    @Query("SELECT * FROM songs WHERE hidden=0 AND remote!='' AND local!=''") suspend fun downloads():List<Song>
    @Query("""SELECT * FROM songs WHERE hidden=0 AND remote!='' AND local!=''
        AND bytes=:bytes AND revision=:version COLLATE NOCASE AND revision=savedRevision""")
    suspend fun downloadedVersion(bytes:Long,version:String):List<Song>
    @Query("SELECT * FROM sources ORDER BY name") fun sources():Flow<List<Source>>
    @Query("SELECT * FROM mix ORDER BY name") fun lists():Flow<List<Mix>>
    @Query("SELECT * FROM mix WHERE name=:name") suspend fun mix(name:String):Mix?
    @Query("SELECT * FROM checkpoint LIMIT 1") suspend fun checkpoint():Checkpoint?
    @Query("SELECT * FROM saved_sessions ORDER BY savedAt DESC, id") fun sessions():Flow<List<SavedSession>>
    @Upsert suspend fun saveSession(row:SavedSession)
    @Query("DELETE FROM saved_sessions WHERE id=:id") suspend fun forgetSession(id:String)
    @Query("SELECT * FROM transfers WHERE error!='$TRANSFER_CANCELED' ORDER BY created") fun transfers():Flow<List<Transfer>>
    @Query("SELECT * FROM transfers WHERE error='' ORDER BY created LIMIT 1") suspend fun next():Transfer?
    @Query("SELECT * FROM transfers ORDER BY created") suspend fun allJobs():List<Transfer>
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun addJobs(rows:List<Transfer>):List<Long>
    @Query("UPDATE transfers SET error='',created=:at WHERE id=:id AND error!=''") suspend fun reviveJob(id:String,at:Long):Int
    @Query("UPDATE transfers SET error=:state WHERE id IN (:ids)") suspend fun markJobs(ids:List<String>,state:String):Int
    // Only an explicit request may restart a paused, failed or canceled row.
    @Transaction suspend fun requestJobs(ids:List<String>,manual:Boolean,at:Long=System.currentTimeMillis()):Int {
        val added=addJobs(ids.map { Transfer(it,created=at) })
        var changed=0
        ids.forEachIndexed { i,id -> changed+=if(added[i]!=-1L) 1 else if(manual) reviveJob(id,at) else 0 }
        return changed
    }
    // The state check and the new copy share a transaction. A pause or cancel therefore
    // either wins, and nothing is saved, or finds the download already finished.
    @Transaction suspend fun commitDownload(id:String,uri:String,revision:String,checksum:Long,allowed:(Song)->Boolean):Song? {
        if(requested(id)==0) return null
        val song=find(id) ?: return null
        if(song.revision!=revision || song.trashed || song.hidden || !allowed(song)) return null
        copyAt(id,uri,revision,true,checksum)
        cancel(id)
        return find(id)
    }
    @Upsert suspend fun save(s:Source)
    @Upsert suspend fun save(s:Song)
    @Upsert suspend fun save(m:Mix)
    @Upsert suspend fun save(q:Checkpoint)
    @Upsert suspend fun enqueue(t:List<Transfer>)
    @Query("DELETE FROM transfers WHERE id=:id") suspend fun cancel(id:String)
    @Query("DELETE FROM transfers WHERE id=:id AND error=''") suspend fun discardJob(id:String)
    @Query("SELECT COUNT(*) FROM transfers WHERE id=:id AND error=''") suspend fun requested(id:String):Int
    @Query("UPDATE transfers SET error=:message WHERE id=:id AND error=''") suspend fun failed(id:String,message:String)
    @Query("UPDATE songs SET count=count+1, played=:at WHERE id=:id") suspend fun played(id:String,at:Long)
    @Query("UPDATE songs SET favorite=:value WHERE id IN (:ids)") suspend fun setFavorite(ids:List<String>,value:Boolean)
    @Transaction suspend fun like(id:String) {
        val index=LibraryIndex(visibleRows())
        val song=index.byId[id] ?: return
        if(song.favorite) {
            index.byId.filterValues { it.id==song.id }.keys.chunked(900).forEach { setFavorite(it,false) }
        } else setFavorite(listOf(song.id),true)
    }
    @Query("""UPDATE songs SET art=:path WHERE id=:id AND art=:expected AND revision=:revision
        AND hidden=0 AND trashed=0""")
    suspend fun replaceCover(id:String,expected:String,revision:String,path:String):Int

    @Query("""UPDATE songs SET originalTitle=coalesce(originalTitle,title),
        originalArtist=coalesce(originalArtist,artist),originalAlbum=coalesce(originalAlbum,album),
        title=:title,artist=:artist,album=:album WHERE id=:id AND hidden=0 AND trashed=0""")
    suspend fun editTags(id:String,title:String,artist:String,album:String):Int
    @Query("""UPDATE songs SET title=originalTitle,artist=originalArtist,album=originalAlbum,
        originalTitle=NULL,originalArtist=NULL,originalAlbum=NULL
        WHERE id=:id AND hidden=0 AND trashed=0 AND originalTitle IS NOT NULL""")
    suspend fun resetTags(id:String):Int
    @Query("""UPDATE songs SET art=:path
        WHERE id=:id AND revision=:revision AND art='' AND hidden=0""")
    suspend fun fillCover(id:String,revision:String,path:String)
    @Query("""UPDATE songs SET title=CASE WHEN originalTitle IS NULL THEN :title ELSE title END,
        artist=CASE WHEN originalTitle IS NULL THEN :artist ELSE artist END,
        album=CASE WHEN originalTitle IS NULL THEN :album ELSE album END,art=:art
        WHERE id=:id AND revision=:revision AND art=:previous""")
    suspend fun updateTags(id:String,revision:String,previous:String,title:String,artist:String,album:String,art:String)
    @Query("UPDATE songs SET local=:uri,savedRevision=:version,managed=:owned,checksum=:checksum WHERE id=:id")
    suspend fun copyAt(id:String,uri:String,version:String,owned:Boolean,checksum:Long = -1)
    @Query("DELETE FROM mix WHERE name=:name") suspend fun dropMix(name:String)
    @Transaction suspend fun deleteMix(name:String) { dropMix(name); forgetSlots(name) }
    @Query("SELECT * FROM playlist_slots WHERE mix=:mix ORDER BY position") suspend fun slotsOf(mix:String):List<PlaylistSlot>
    @Query("SELECT DISTINCT mix FROM playlist_slots WHERE video=:video AND song='' ORDER BY mix")
    suspend fun playlistsWaiting(video:String):List<String>
    @Upsert suspend fun saveSlots(rows:List<PlaylistSlot>)
    @Query("DELETE FROM playlist_slots WHERE mix=:mix") suspend fun forgetSlots(mix:String)
    @Query("""SELECT COUNT(DISTINCT p.id) FROM personal_downloads p
        JOIN playlist_slots s ON p.address='https://www.youtube.com/watch?v=' || s.video
        WHERE s.mix=:mix AND p.bitrate>=0 AND p.state IN ('queued','running','waiting','converting','checking')""")
    suspend fun playlistPending(mix:String):Int
    /** Puts a finished download in every playlist that waits for it, at its original position. */
    @Transaction suspend fun fillSlots(video:String,song:String) {
        for(name in playlistsWaiting(video)) {
            val current=mix(name)
            if(current==null) { forgetSlots(name); continue }
            val before=slotsOf(name)
            val after=before.map { if(it.video==video && it.song.isEmpty()) it.copy(song=song) else it }
            save(Mix(name,placeSongs(current.ids,before,after)))
            saveSlots(after)
        }
    }
    @Query("DELETE FROM sources WHERE id=:id") suspend fun remove(id:String)
    @Query("UPDATE songs SET hidden=1 WHERE source=:source AND (remote='' OR local='')") suspend fun hide(source:String)
    @Query("DELETE FROM transfers WHERE id IN (SELECT id FROM songs WHERE source=:source)") suspend fun clearJobs(source:String)
    @Transaction suspend fun forget(source:String) { remove(source); hide(source); clearJobs(source) }
    @Transaction suspend fun merge(s:Song) {
        val old = find(s.id)
        if (old == null) { save(s); return }
        // Keep profile edits through scans. A new source revision also renews the reset target.
        val edited=old.originalTitle!=null
        val refresh=edited && s.revision!=old.revision && s.originalTitle==null
        save(s.copy(
            title=if(edited) old.title else s.originalTitle ?: s.title,
            artist=if(edited) old.artist else s.originalArtist ?: s.artist,
            album=if(edited) old.album else s.originalAlbum ?: s.album,
            originalTitle=if(refresh) s.title else old.originalTitle,
            originalArtist=if(refresh) s.artist else old.originalArtist,
            originalAlbum=if(refresh) s.album else old.originalAlbum,
            favorite=old.favorite, count=old.count, played=old.played, added=old.added,
            local=if(s.cloud) old.local else s.local, managed=old.managed,
            checksum=old.checksum,savedRevision=old.savedRevision,
            art=if(File(old.art).name.startsWith("custom-") || File(s.art).name.startsWith("custom-"))
                old.art else s.art.ifEmpty { old.art },
            duration=s.duration.takeIf { it>0 } ?: old.duration
        ))
    }
    @Transaction suspend fun edit(name:String, change:(List<String>)->List<String>) {
        val index=LibraryIndex(visibleRows())
        save(Mix(name,index.edit(mix(name)?.ids.orEmpty(),change)))
    }
    @Transaction suspend fun appendToMix(name: String, ids: List<String>): Int? {
        val mix = mix(name) ?: return null
        val index = LibraryIndex(visibleRows())
        val existing = index.playlistIds(mix.ids).toHashSet()
        val additions = ids.filter { id -> index.byId[id]?.id?.let(existing::add) == true }
        if (additions.isNotEmpty()) {
            save(mix.copy(ids = index.edit(mix.ids) { it + additions }))
        }
        return additions.size
    }
}

@Database(entities=[Song::class, Source::class, Mix::class, Checkpoint::class, Transfer::class, Listening::class, SavedSession::class, PersonalDownload::class, PlaylistSlot::class],
    version=7,autoMigrations=[AutoMigration(from=1,to=2),AutoMigration(from=2,to=3),AutoMigration(from=3,to=4),AutoMigration(from=4,to=5),AutoMigration(from=5,to=6),AutoMigration(from=6,to=7)],exportSchema=true)
@TypeConverters(IdConverter::class)
abstract class LibraryDb: RoomDatabase() { abstract fun dao():LibraryDao }

data class Options(
    val skin:Skin=Skin.DARK, val start:Section=Section.SONGS, val separate:Boolean=false,
    val dynamic:Boolean=true, val target:String="", val wifi:Boolean=true, val onPlay:Boolean=false,
    val offline:OfflineRule=OfflineRule.SKIP, val delete:DeleteRule=DeleteRule.KEEP, val fade:Int=0,
    val driveAccount:String="", val car:List<Shortcut> = Shortcut.entries.take(4),
    val eq:List<Int> = emptyList(), val widgetDark:Boolean=true,
    val eqPreset:EqPreset=if(eq.any { it!=0 }) EqPreset.CUSTOM else EqPreset.FLAT,
    val personalTarget:String="", val personalBitrate:Int=0
)
private val Context.preferences by preferencesDataStore(name="options")
private fun prefs(p:Preferences,prefix:String):Options {
    fun str(k:String) = p[stringPreferencesKey(prefix+k)].orEmpty()
    fun flag(k:String, d:Boolean=false) = p[booleanPreferencesKey(prefix+k)] ?: d
    val levels=str("eq").split(',').mapNotNull { it.toIntOrNull() }
    return Options(
        Skin.entries.find { it.name==str("skin") } ?: Skin.DARK,
        Section.entries.find { it.name==str("start") } ?: Section.SONGS,
        flag("separate"),flag("dynamic",true),str("target"),flag("wifi",true),flag("onPlay"),
        OfflineRule.entries.find { it.name==str("offline") } ?: OfflineRule.SKIP,
        DeleteRule.entries.find { it.name==str("delete") } ?: DeleteRule.KEEP,
        str("fade").toIntOrNull() ?: 0,str("account"),
        str("car").split(',').mapNotNull { key -> Shortcut.entries.find { it.name==key } }.distinct().ifEmpty { Shortcut.entries.take(4) },
        levels,flag("widgetDark",true),
        EqPreset.entries.find { it.name==str("eqPreset") }
            ?: if(levels.any { it!=0 }) EqPreset.CUSTOM else EqPreset.FLAT,
        str("personalTarget"),str("personalBitrate").toIntOrNull() ?: 0)
}

class Ouvira: Application(), androidx.work.Configuration.Provider {
    override val workManagerConfiguration get()=androidx.work.Configuration.Builder().build()
    val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    val profiles by lazy { LocalProfiles(this) }
    val db get()=profiles.active.db
    val dao get() = db.dao()
    // Distinguish a cold start from a loaded, genuinely empty library.
    internal val loadingLibrary=LibraryIndex(emptyList())
    internal val library get()=profiles.active.library
    val options get()=profiles.active.options
    internal fun settings(prefix:String)=preferences.data.map { prefs(it,prefix) }
    internal suspend fun readOptionsFor(id:String)=settings(if(id=="local") "" else "$id.").first()
    suspend fun readOptions() = settings(profiles.active.prefix).first()
    suspend fun setDriveAccount(email:String) {
        val prefix=profiles.active.prefix
        preferences.edit { p->
            val key=stringPreferencesKey(prefix+"account")
            val previous=p[key].orEmpty()
            if(email.isNotBlank() && previous.isNotBlank() && previous!=email)
                throw java.io.IOException("Desconecte a conta atual antes de trocar de Drive.")
            p[key]=email
        }
    }
    fun change(transform:(Options)->Options) = changeFor(profiles.active.prefix,transform)
    private fun changeFor(prefix:String,transform:(Options)->Options) = scope.launch {
        editOptions(prefix,transform)
    }
    internal suspend fun editOptions(prefix:String,transform:(Options)->Options) {
        preferences.edit { p ->
            val o = transform(prefs(p,prefix))
            fun set(k:String,v:Any) { if(v is Boolean) p[booleanPreferencesKey(prefix+k)] = v else p[stringPreferencesKey(prefix+k)] = v.toString() }
            set("skin",o.skin); set("start",o.start); set("separate",o.separate); set("dynamic",o.dynamic)
            set("target",o.target); set("wifi",o.wifi); set("onPlay",o.onPlay); set("offline",o.offline)
            set("personalTarget",o.personalTarget); set("personalBitrate",o.personalBitrate)
            set("delete",o.delete); set("fade",o.fade)
            set("car",o.car.joinToString(","){ it.name }); set("eq",o.eq.joinToString(",")); set("widgetDark",o.widgetDark)
            set("eqPreset",o.eqPreset.name)
        }
    }
    val notices=MutableSharedFlow<String>(extraBufferCapacity=12)
    val progress=MutableStateFlow<Pair<String,Int>?>(null)
    val drive by lazy { Drive(this) }
    val files get()=profiles.active.files
    val playback get()=profiles.active.playback
    val covers get()=profiles.active.coverDirectory.apply { mkdirs() }
    override fun onCreate() {
        super.onCreate()
        profiles.active.startTravel()
        scope.launch { readOptions(); scheduleSync(); restorePersonal(profiles.active) }
    }
}
