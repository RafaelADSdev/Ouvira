package app.ouvira

import android.content.Context
import android.content.Intent
import androidx.lifecycle.lifecycleScope
import androidx.room.Room
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import java.util.UUID

// Each local profile owns a Room database, including its sources, downloads, history
// and checkpoints. Keep the original paths and preference keys for the pilot.
class ProfileLibrary(private val app:Ouvira,val id:String) {
    val prefix=if(id=="local") "" else "$id."
    private val owner=CoroutineScope(app.scope.coroutineContext+SupervisorJob(app.scope.coroutineContext[Job]))
    val db by lazy { Room.databaseBuilder(app,LibraryDb::class.java,prefix+"library.db").build() }
    val coverDirectory=java.io.File(app.filesDir,if(id=="local")"covers" else "profile-art/$id")
    val files by lazy { LibraryFiles(app) }
    internal val library by lazy {
        app.personalIndexFlow(db.dao().watchRows().conflate().distinctUntilChanged(),id).flowOn(Dispatchers.Default)
            .stateIn(owner,SharingStarted.WhileSubscribed(5000,0),app.loadingLibrary)
    }
    val options by lazy { app.settings(prefix).stateIn(owner,SharingStarted.Eagerly,Options()) }
    val playback=PlaybackState()
    internal val sound by lazy { OutputSettings(app,id) }
    internal val privacy by lazy { ListeningPrivacy(this,app) }
    var finalWrites:Job?=null
    internal fun startTravel() = app.watchTravel(this,owner)
    fun close() {
        owner.cancel()
        app.scope.launch {
            finalWrites?.join()
            withContext(Dispatchers.IO) { db.close() }
        }
    }
}

class LocalProfiles(private val app:Ouvira) {
    private val prefs=app.getSharedPreferences("ouvira_profiles",Context.MODE_PRIVATE)
    private fun entries()=JSONObject(prefs.getString("profiles","{}")!!).apply {
        if(!has("local")) put("local","Principal")
    }
    fun list():Map<String,String> = entries().let { obj->
        obj.keys().asSequence().associateWith { obj.getString(it) }
    }
    @Volatile var active=ProfileLibrary(app,prefs.getString("active","local")!!)
        private set
    val work=Mutex()
    val playerRunning=MutableStateFlow(false)
    fun create(label:String):String {
        val name=label.trim()
        require(name.length in 1..40 && list().values.none { it.equals(name,true) })
        val id=UUID.randomUUID().toString()
        check(prefs.edit().putString("profiles",entries().put(id,name).toString()).commit())
        return id
    }
    internal fun activate(id:String):ProfileLibrary {
        check(!playerRunning.value && id in list())
        val old=active
        check(prefs.edit().putString("active",id).commit())
        app.drive.clear()
        active=ProfileLibrary(app,id)
        active.startTravel()
        return old
    }
}

internal fun MainActivity.changeProfile(vm:LibraryModel,id:String) {
    val app=vm.app
    val profiles=app.profiles
    if(id==profiles.active.id || vm.controller==null)return
    if(profiles.work.isLocked || app.files.status.value.isNotEmpty()) {
        vm.message("Aguarde a atualização ou o download terminar.")
        return
    }
    lifecycleScope.launch {
        if(!profiles.work.tryLock())return@launch
        try {
            vm.controller?.pause()
            vm.releasePlayer()
            stopService(Intent(this@changeProfile,MusicService::class.java))
            val stopped=withTimeoutOrNull(3500) { profiles.playerRunning.first { !it }; true } == true
            if(stopped) {
                val options=app.readOptionsFor(id)
                // Keep Room open until the old activity's collectors are gone.
                val retired=profiles.activate(id)
                app.cancelPersonalWork(retired.id)
                app.clearPersonalNotices(retired.id)
                lifecycle.addObserver(object:androidx.lifecycle.DefaultLifecycleObserver {
                    override fun onDestroy(owner:androidx.lifecycle.LifecycleOwner){ retired.close() }
                })
                app.transfers(options.wifi)
                app.restorePersonal(profiles.active)
            } else android.widget.Toast.makeText(app,"Desconecte o Android Auto ou outro controle e tente novamente.",android.widget.Toast.LENGTH_LONG).show()
            startActivity(Intent(this@changeProfile,MainActivity::class.java).apply {
                flags=Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
        } finally { profiles.work.unlock() }
    }
}
