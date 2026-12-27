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
    val hidden:Boolean = false, val checksum:Long = -1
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
@Entity(tableName="checkpoint")
data class Checkpoint(@PrimaryKey val key:Int = 1, val ids:List<String>, val current:Int,
                      val position:Long, val shuffle:Boolean, val repeat:Int)
@Entity(tableName="transfers")
data class Transfer(@PrimaryKey val id:String, val error:String="", val created:Long=System.currentTimeMillis())

class IdConverter {
    @TypeConverter fun ids(value:String) = value.split('\n').filter { it.isNotEmpty() }
    @TypeConverter fun packed(ids:List<String>) = ids.joinToString("\n")
}

@Dao
interface LibraryDao {
    @Query("SELECT * FROM songs WHERE hidden=0 ORDER BY title COLLATE NOCASE") fun watch(): Flow<List<Song>>
    @Query("SELECT * FROM songs WHERE id=:id") suspend fun find(id:String):Song?
    @Query("SELECT * FROM songs WHERE source=:source") suspend fun from(source:String):List<Song>
    @Query("SELECT * FROM songs WHERE hidden=0") suspend fun catalog():List<Song>
    @Query("SELECT * FROM sources ORDER BY name") fun sources():Flow<List<Source>>
    @Query("SELECT * FROM mix ORDER BY name") fun lists():Flow<List<Mix>>
    @Query("SELECT * FROM mix WHERE name=:name") suspend fun mix(name:String):Mix?
    @Query("SELECT * FROM checkpoint LIMIT 1") suspend fun checkpoint():Checkpoint?
    @Query("SELECT * FROM transfers ORDER BY created") fun transfers():Flow<List<Transfer>>
    @Query("SELECT * FROM transfers WHERE error='' ORDER BY created LIMIT 1") suspend fun next():Transfer?
    @Upsert suspend fun save(s:Source)
    @Upsert suspend fun save(s:Song)
    @Upsert suspend fun save(m:Mix)
    @Upsert suspend fun save(q:Checkpoint)
    @Upsert suspend fun enqueue(t:List<Transfer>)
    @Query("DELETE FROM transfers WHERE id=:id") suspend fun cancel(id:String)
    @Query("SELECT COUNT(*) FROM transfers WHERE id=:id") suspend fun requested(id:String):Int
    @Query("UPDATE transfers SET error=:message WHERE id=:id") suspend fun failed(id:String,message:String)
    @Query("UPDATE songs SET count=count+1, played=:at WHERE id=:id") suspend fun played(id:String,at:Long)
    @Query("UPDATE songs SET favorite=NOT favorite WHERE id=:id") suspend fun like(id:String)
    @Query("UPDATE songs SET local=:uri,savedRevision=:version,managed=:owned,checksum=:checksum WHERE id=:id")
    suspend fun copyAt(id:String,uri:String,version:String,owned:Boolean,checksum:Long = -1)
    @Query("DELETE FROM mix WHERE name=:name") suspend fun deleteMix(name:String)
    @Query("DELETE FROM sources WHERE id=:id") suspend fun remove(id:String)
    @Query("UPDATE songs SET hidden=1 WHERE source=:source AND (remote='' OR local='')") suspend fun hide(source:String)
    @Query("DELETE FROM transfers WHERE id IN (SELECT id FROM songs WHERE source=:source)") suspend fun clearJobs(source:String)
    @Query("UPDATE songs SET hidden=1 WHERE local=:uri AND remote=''") suspend fun hideDuplicate(uri:String)
    @Transaction suspend fun forget(source:String) { remove(source); hide(source); clearJobs(source) }
    @Transaction suspend fun merge(s:Song) {
        val old = find(s.id)
        if (old == null) save(s) else save(s.copy(
            favorite=old.favorite, count=old.count, played=old.played, added=old.added,
            local=if(s.cloud) old.local else s.local, managed=old.managed,
            checksum=old.checksum,savedRevision=old.savedRevision, art=s.art.ifEmpty { old.art },
            duration=s.duration.takeIf { it>0 } ?: old.duration
        ))
    }
    @Transaction suspend fun edit(name:String, change:(List<String>)->List<String>) {
        save(Mix(name, change(mix(name)?.ids.orEmpty()).distinct()))
    }
}

@Database(entities=[Song::class, Source::class, Mix::class, Checkpoint::class, Transfer::class],
    version=1,exportSchema=true)
@TypeConverters(IdConverter::class)
abstract class LibraryDb: RoomDatabase() { abstract fun dao():LibraryDao }

data class Options(
    val skin:Skin=Skin.DARK, val start:Section=Section.SONGS, val separate:Boolean=false,
    val dynamic:Boolean=true, val target:String="", val wifi:Boolean=true, val onPlay:Boolean=false,
    val offline:OfflineRule=OfflineRule.SKIP, val delete:DeleteRule=DeleteRule.KEEP, val fade:Int=0,
    val driveAccount:String="", val car:List<Shortcut> = Shortcut.entries.take(4),
    val eq:List<Int> = emptyList(), val widgetDark:Boolean=true
)
private val Context.preferences by preferencesDataStore(name="options")
private fun prefs(p:Preferences):Options {
    fun str(k:String) = p[stringPreferencesKey(k)].orEmpty()
    fun flag(k:String, d:Boolean=false) = p[booleanPreferencesKey(k)] ?: d
    return Options(
        Skin.entries.find { it.name==str("skin") } ?: Skin.DARK,
        Section.entries.find { it.name==str("start") } ?: Section.SONGS,
        flag("separate"),flag("dynamic",true),str("target"),flag("wifi",true),flag("onPlay"),
        OfflineRule.entries.find { it.name==str("offline") } ?: OfflineRule.SKIP,
        DeleteRule.entries.find { it.name==str("delete") } ?: DeleteRule.KEEP,
        str("fade").toIntOrNull() ?: 0,str("account"),
        str("car").split(',').mapNotNull { key -> Shortcut.entries.find { it.name==key } }.distinct().ifEmpty { Shortcut.entries.take(4) },
        str("eq").split(',').mapNotNull { it.toIntOrNull() },flag("widgetDark",true))
}

class Ouvira: Application(), androidx.work.Configuration.Provider {
    override val workManagerConfiguration get()=androidx.work.Configuration.Builder().build()
    val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    val db by lazy { Room.databaseBuilder(this,LibraryDb::class.java,"library.db").build() }
    val dao get() = db.dao()
    val options by lazy { preferences.data.map(::prefs).stateIn(scope,SharingStarted.Eagerly,Options()) }
    suspend fun readOptions() = prefs(preferences.data.first())
    fun change(transform:(Options)->Options) = scope.launch {
        preferences.edit { p ->
            val o = transform(prefs(p))
            fun set(k:String,v:Any) { if(v is Boolean) p[booleanPreferencesKey(k)] = v else p[stringPreferencesKey(k)] = v.toString() }
            set("skin",o.skin); set("start",o.start); set("separate",o.separate); set("dynamic",o.dynamic)
            set("target",o.target); set("wifi",o.wifi); set("onPlay",o.onPlay); set("offline",o.offline)
            set("delete",o.delete); set("fade",o.fade); set("account",o.driveAccount)
            set("car",o.car.joinToString(","){ it.name }); set("eq",o.eq.joinToString(",")); set("widgetDark",o.widgetDark)
        }
    }
    val notices=MutableSharedFlow<String>(extraBufferCapacity=12)
    val progress=MutableStateFlow<Pair<String,Int>?>(null)
    val drive by lazy { Drive(this) }
    val files by lazy { LibraryFiles(this) }
    val playback = PlaybackState()
    val covers get()= File(filesDir,"covers").apply { mkdirs() }
    override fun onCreate() {
        super.onCreate()
        scope.launch { readOptions(); scheduleSync() }
    }
}
