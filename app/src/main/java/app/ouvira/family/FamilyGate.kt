package app.ouvira

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import app.ouvira.access.AccessStore
import app.ouvira.access.Profiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

internal object FamilyGate {
    @Volatile private var shared: Pair<Context, FamilyStore>? = null

    internal fun store(context: Context): FamilyStore {
        val app = context.applicationContext
        shared?.let { if (it.first === app) return it.second }
        return synchronized(this) {
            shared?.takeIf { it.first === app }?.second ?: FamilyStore(app).also { shared = app to it }
        }
    }

    fun isProtected(context: Context, profile: String): Boolean =
        profile != FAMILY_PRINCIPAL && store(context).rules(profile).isProtected

    fun allows(context: Context, profile: String, song: Song, now: Long): Boolean {
        if (profile == FAMILY_PRINCIPAL) return true
        val store = store(context)
        val rules = store.rules(profile)
        if (!rules.isProtected) return true
        if (rules.damaged) return false
        val minute = if (rules.windows.isEmpty()) 0 else store.minute(now)
        return rules.allows(song.id, minute, AccessStore.get(context).state.value.permits(profile, song, now))
    }

    fun volumeLimit(context: Context, profile: String): Float =
        if (profile == FAMILY_PRINCIPAL) 1f else store(context).rules(profile).volumeLimit

    fun revision(context: Context): StateFlow<Long> = store(context).revision
}

internal enum class FamilyPinStatus { MISSING, READY, UNAVAILABLE }
internal enum class FamilyPinOutcome { ACCEPTED, INCORRECT, LOCKED, UNAVAILABLE, PROFILE_CHANGED }
internal class FamilyEditor(val profile: String) {
    @Volatile var closed: Boolean = false
        private set

    fun close() { closed = true }
}

internal data class FamilyPinResult(
    val outcome: FamilyPinOutcome,
    val waitMs: Long = 0,
    val editor: FamilyEditor? = null
)

internal class FamilyStore(
    private val context: Context,
    private val activeProfile: () -> String = { Profiles.read(context).active },
    private val clock: () -> FamilyClock = {
        FamilyClock(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1))
    }
) {
    private val directory = File(context.noBackupFilesDir, "ouvira-family")
    private val rulesByProfile = ConcurrentHashMap<String, FamilyRules>()
    private val inWindow = ConcurrentHashMap<String, Boolean>()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val writes = Mutex()
    private var authorizedEditor: FamilyEditor? = null

    @Volatile private var zone = ZoneId.systemDefault()
    @Volatile private var minuteCache: Pair<Long, Int>? = null

    init {
        val timeEvents = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
                    zone = ZoneId.systemDefault()
                    minuteCache = null
                }
                val now = System.currentTimeMillis()
                var changed = false
                for ((profile, rules) in rulesByProfile) {
                    if (!rules.enabled || rules.windows.isEmpty()) continue
                    val allowed = rules.matchesTime(minute(now))
                    if (inWindow.replace(profile, allowed) == !allowed) changed = true
                }
                if (changed) changes.update { it + 1 }
            }
        }, timeEvents, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun minute(now: Long): Int {
        val epochMinute = Math.floorDiv(now, 60_000L)
        val cached = minuteCache
        if (cached?.first == epochMinute) return cached.second
        return familyMinute(now, zone).also { minuteCache = epochMinute to it }
    }

    fun rules(profile: String): FamilyRules {
        if (profile == FAMILY_PRINCIPAL) return FamilyRules()
        rulesByProfile[profile]?.let { return it }
        return rulesByProfile.computeIfAbsent(profile) {
            val value = runCatching { read(profileFile(profile))?.let(::decodeFamilyRules) ?: FamilyRules() }
                .getOrElse { FamilyRules(damaged = true) }
            updateWindow(profile, value)
            value
        }
    }

    suspend fun pinStatus(): FamilyPinStatus = withContext(Dispatchers.IO) {
        runCatching { if (readPin() == null) FamilyPinStatus.MISSING else FamilyPinStatus.READY }
            .getOrDefault(FamilyPinStatus.UNAVAILABLE)
    }

    suspend fun enroll(profile: String, pin: CharArray): FamilyPinResult = usingPin(pin) {
        if (profile != FAMILY_PRINCIPAL || activeProfile() != profile) return@usingPin profileChanged()
        if (!validFamilyPin(pin) || readPin() != null) return@usingPin unavailable()
        val record = FamilyPinRecord.create(pin)
        if (activeProfile() != profile) return@usingPin profileChanged()
        write(pinFile(), record.encode())
        changes.update { it + 1 }
        FamilyPinResult(FamilyPinOutcome.ACCEPTED)
    }

    suspend fun verify(profile: String, pin: CharArray, forEditing: Boolean): FamilyPinResult = usingPin(pin) {
        if (activeProfile() != profile || (forEditing && profile == FAMILY_PRINCIPAL)) return@usingPin profileChanged()
        val record = readPin() ?: return@usingPin unavailable()
        val now = clock()
        val remaining = record.attempts.remaining(now)
        if (remaining > 0) return@usingPin FamilyPinResult(FamilyPinOutcome.LOCKED, remaining)
        if (!validFamilyPin(pin)) return@usingPin FamilyPinResult(FamilyPinOutcome.INCORRECT)

        // Reserve the attempt on disk before verification so killing the app cannot erase it.
        val reserved = record.attempts.reserve(now)
        write(pinFile(), record.withAttempts(reserved).encode())
        if (!record.verifies(pin)) {
            val wait = reserved.remaining(clock())
            return@usingPin FamilyPinResult(if (wait > 0) FamilyPinOutcome.LOCKED else FamilyPinOutcome.INCORRECT, wait)
        }
        write(pinFile(), record.withAttempts(FamilyAttempts()).encode())
        if (activeProfile() != profile) return@usingPin profileChanged()
        authorizedEditor?.close()
        val editor = if (forEditing) FamilyEditor(profile) else null
        authorizedEditor = editor
        FamilyPinResult(FamilyPinOutcome.ACCEPTED, editor = editor)
    }

    suspend fun update(editor: FamilyEditor, change: (FamilyRules) -> FamilyRules): Boolean = withContext(Dispatchers.IO) {
        writes.withLock {
            val profile = editor.profile
            if (editor.closed || authorizedEditor !== editor || profile == FAMILY_PRINCIPAL || activeProfile() != profile) {
                return@withLock false
            }
            val previous = rules(profile)
            if (previous.damaged) return@withLock false
            val next = change(previous)
            if (next == previous) return@withLock true
            runCatching { write(profileFile(profile), encodeFamilyRules(next)) }.getOrElse { return@withLock false }
            rulesByProfile[profile] = next
            updateWindow(profile, next)
            changes.update { it + 1 }
            true
        }
    }

    private fun updateWindow(profile: String, rules: FamilyRules) {
        if (rules.enabled && rules.windows.isNotEmpty()) {
            inWindow[profile] = rules.matchesTime(minute(System.currentTimeMillis()))
        } else inWindow.remove(profile)
    }

    private suspend fun usingPin(pin: CharArray, action: () -> FamilyPinResult): FamilyPinResult = try {
        withContext(Dispatchers.IO) { writes.withLock { runCatching(action).getOrElse { unavailable() } } }
    } finally {
        pin.fill('\u0000')
    }

    private fun profileChanged() = FamilyPinResult(FamilyPinOutcome.PROFILE_CHANGED)
    private fun unavailable() = FamilyPinResult(FamilyPinOutcome.UNAVAILABLE)
    private fun pinFile() = AtomicFile(File(directory, "responsavel.json"))
    private fun readPin() = read(pinFile())?.let(FamilyPinRecord::decode)

    private fun profileFile(profile: String): AtomicFile {
        require(profile.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        return AtomicFile(File(directory, "perfil-$profile.json"))
    }

    private fun read(file: AtomicFile): String? = try {
        file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (error: FileNotFoundException) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw error
        null
    }

    private fun write(file: AtomicFile, value: String) {
        check(directory.isDirectory || directory.mkdirs())
        val output = file.startWrite()
        try {
            output.write(value.toByteArray(Charsets.UTF_8))
            output.fd.sync()
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        check(read(file) == value)
    }
}

internal fun encodeFamilyRules(rules: FamilyRules): String = JSONObject().put("version", 1)
    .put("enabled", rules.enabled).put("mode", rules.mode.name).put("assistance", rules.assistance)
    .put("volume", rules.volume)
    .put("windows", JSONArray().apply {
        rules.windows.forEach { put(JSONArray().put(it.start).put(it.end)) }
    })
    .put("decisions", JSONObject().apply { rules.decisions.forEach { (id, decision) -> put(id, decision.name) } })
    .toString()

internal fun decodeFamilyRules(raw: String): FamilyRules {
    val json = JSONObject(raw)
    require(json.getInt("version") == 1)
    val windows = json.getJSONArray("windows")
    require(windows.length() <= FAMILY_MAX_WINDOWS)
    val decisions = json.getJSONObject("decisions")
    return FamilyRules(json.getBoolean("enabled"), FamilyMode.valueOf(json.getString("mode")),
        json.getBoolean("assistance"), json.getInt("volume"),
        List(windows.length()) { index -> windows.getJSONArray(index).let { FamilyWindow(it.getInt(0), it.getInt(1)) } },
        decisions.keys().asSequence().associateWith { FamilyDecision.valueOf(decisions.getString(it)) })
}
