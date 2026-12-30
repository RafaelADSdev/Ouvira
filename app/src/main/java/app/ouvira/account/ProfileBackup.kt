package app.ouvira

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal const val DRIVE_BACKUP_LIMIT = 4_900_000
private const val HISTORY_LIMIT = 150_000

internal data class PortableSound(val general: LevelMode, val tunings: List<OutputTuning?>)
internal data class PortableDj(val discovery: Int = 50, val more: List<Int> = emptyList(), val hide: List<Int> = emptyList()) {
    companion object {
        fun capture(index: LibraryIndex, taste: DjTaste): PortableDj {
            val tracks = index.songs.sortedBy { it.id }
            val resolved = taste.resolve(index, false)
            return PortableDj(taste.discovery, tracks.indices.filter { tracks[it].id in resolved.boosted },
                tracks.indices.filter { tracks[it].id in resolved.hidden })
        }
    }

    fun merge(preferences: DjPreferences, matches: List<LibraryBackupMatch>) {
        val current = preferences.read()
        fun ids(positions: List<Int>) = positions.mapNotNull { matches[it].songId }.toSet()
        preferences.prefs.edit().putInt("discovery", discovery)
            .putStringSet("more", current.boosted + (ids(more) - current.hidden))
            .putStringSet("hide", current.hidden + (ids(hide) - current.boosted)).apply()
    }
}
internal data class BackupPlay(val track: Int, val plays: Int, val last: Long)
internal data class BackupHour(val track: Int, val day: Long, val hour: Int, val ms: Long)
internal data class BackupHistory(val plays: List<BackupPlay>, val hours: List<BackupHour>) {
    companion object {
        fun capture(index: LibraryIndex, rows: List<Listening>): BackupHistory {
            // Same ordering as prepareLibraryBackup. Local song IDs never leave the phone.
            val tracks = index.songs.sortedBy { it.id }
            val positions = tracks.mapIndexed { i, song -> song.id to i }.toMap()
            val plays = tracks.mapIndexedNotNull { i, s ->
                if (s.count > 0 || s.played > 0) BackupPlay(i, s.count, s.played) else null
            }
            val hours = rows.mapNotNull { row ->
                val position = positions[index.byId[row.song]?.id] ?: return@mapNotNull null
                BackupHour(position, row.day, row.hour, row.ms)
            }
            require(hours.size <= HISTORY_LIMIT)
            return BackupHistory(plays, hours)
        }
    }

    // A repeated restore must never double the listening time.
    suspend fun merge(dao: LibraryDao, matches: List<LibraryBackupMatch>) {
        for (p in plays) matches[p.track].songId?.let { dao.mergePlayback(it, p.plays, p.last) }
        for (h in hours) matches[h.track].songId?.let {
            val row = Listening(it, h.day, h.hour, h.ms)
            if (dao.insertTime(row) == -1L) dao.mergeListening(it, h.day, h.hour, h.ms)
        }
    }
}

// Keep account, directories, automatic downloads/deletion and permissions on their own device.
internal fun portableOptions(source: Options, destination: Options = Options()) = destination.copy(
    skin = source.skin, start = source.start, separate = source.separate, dynamic = source.dynamic,
    offline = source.offline, fade = source.fade, car = source.car, eq = source.eq,
    eqPreset = source.eqPreset, widgetDark = source.widgetDark
)

internal data class ProfileBackup(
    val library: LibraryBackup, val options: Options, val sound: PortableSound,
    val history: BackupHistory?, val omitted: Int = 0, val dj: PortableDj = PortableDj()
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(bytes)).use { out ->
            out.writeUTF("ouvira-profile/1")
            val json = encodeLibraryBackup(library)
            out.writeInt(json.size)
            out.write(json)
            with(options) {
                out.writeUTF(skin.name)
                out.writeUTF(start.name)
                out.writeBoolean(separate)
                out.writeBoolean(dynamic)
                out.writeBoolean(widgetDark)
                out.writeUTF(offline.name)
                out.writeInt(fade)
                out.writeUTF(car.joinToString(",") { it.name })
                out.writeUTF(OutputTuning(eqPreset, eq, sound.general).encode())
            }
            require(sound.tunings.size == manualSounds.size)
            sound.tunings.forEach { out.writeUTF(it?.encode().orEmpty()) }
            out.writeInt(dj.discovery)
            for (indices in listOf(dj.more, dj.hide)) {
                out.writeInt(indices.size)
                indices.forEach(out::writeInt)
            }
            out.writeBoolean(history != null)
            history?.let {
                out.writeInt(it.plays.size)
                for (p in it.plays) { out.writeInt(p.track); out.writeInt(p.plays); out.writeLong(p.last) }
                out.writeInt(it.hours.size)
                for (h in it.hours) {
                    out.writeInt(h.track); out.writeLong(h.day); out.writeInt(h.hour); out.writeLong(h.ms)
                }
            }
        }
        requireBackup(bytes.size() <= DRIVE_BACKUP_LIMIT, "Backup muito grande. Tente sem o histórico.")
        return bytes.toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): ProfileBackup {
            require(bytes.size in 1..DRIVE_BACKUP_LIMIT)
            return DataInputStream(GZIPInputStream(bytes.inputStream())).use { input ->
                with(input) {
                    require(readUTF() == "ouvira-profile/1")
                    val json = ByteArray(readInt().also { require(it in 1..8*1024*1024) })
                    readFully(json)
                    val library = readLibraryBackup(json.inputStream())
                    val skin = Skin.valueOf(readUTF())
                    val start = Section.valueOf(readUTF())
                    val separate = readBoolean()
                    val dynamic = readBoolean()
                    val widget = readBoolean()
                    val offline = OfflineRule.valueOf(readUTF())
                    val fade = readInt().also { require(it in 0..12) }
                    val car = readUTF().split(',').map(Shortcut::valueOf)
                    require(car.size in 1..4 && car.distinct() == car)
                    fun tuning(raw: String) = requireNotNull(OutputTuning.decode(raw)).also {
                        require(it.levels.size <= 64 && it.encode() == raw)
                    }
                    val global = tuning(readUTF())
                    val sound = PortableSound(global.mode, manualSounds.map {
                        readUTF().takeIf(String::isNotBlank)?.let(::tuning)
                    })
                    val options = Options(skin, start, separate, dynamic, widgetDark = widget, offline = offline,
                        fade = fade, car = car, eqPreset = global.preset, eq = global.levels)
                    fun track() = readInt().also { require(it in library.tracks.indices) }
                    fun votes() = List(readInt().also { require(it in 0..library.tracks.size) }) { track() }
                    val dj = PortableDj(readInt().also { require(it in 0..100) }, votes(), votes())
                    require(dj.more.intersect(dj.hide.toSet()).isEmpty())
                    val history = if (!readBoolean()) null else {
                        val plays = List(readInt().also { require(it in 0..library.tracks.size) }) {
                            BackupPlay(track(), readInt().also { require(it in 0..100_000_000) },
                                readLong().also { require(it in 0..32_503_680_000_000L) })
                        }
                        val hours = List(readInt().also { require(it in 0..HISTORY_LIMIT) }) {
                            BackupHour(track(), readLong().also { require(it in 0..365241L) },
                                readInt().also { require(it in 0..23) },
                                readLong().also { require(it in 1..86_400_000L) })
                        }
                        BackupHistory(plays, hours)
                    }
                    require(read() == -1)
                    ProfileBackup(library, options, sound, history, dj = dj)
                }
            }
        }
    }
}
