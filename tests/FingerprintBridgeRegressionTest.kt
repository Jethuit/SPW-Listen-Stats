@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.AudioFingerprint
import com.jethuit.spw.listenstats.data.BackupBundle
import com.jethuit.spw.listenstats.data.BackupCodec
import com.jethuit.spw.listenstats.data.BackupService
import com.jethuit.spw.listenstats.data.ChartBucket
import com.jethuit.spw.listenstats.data.HostDatabase
import com.jethuit.spw.listenstats.data.ListeningDetailsCalculator
import com.jethuit.spw.listenstats.data.ListeningEvent
import com.jethuit.spw.listenstats.data.ListeningSpan
import com.jethuit.spw.listenstats.data.LiveStore
import com.jethuit.spw.listenstats.data.SqliteDriver
import com.jethuit.spw.listenstats.data.StatsStore
import com.jethuit.spw.listenstats.data.TrackFingerprintIndex
import com.jethuit.spw.listenstats.data.TrackMeta
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

fun checkFingerprintBridge(root: Path) = runBlocking {
    Files.createDirectories(root)
    PluginState.pluginPath = root.resolve("workshop/plugins/listenstats").toString()
    PluginState.pluginId = "com.jethuit.spw.listenstats"
    LiveStore.load()
    val manager = Proxy.newProxyInstance(WorkshopApi.Manager::class.java.classLoader,
        arrayOf(WorkshopApi.Manager::class.java)) { _, method, _ -> method.name == "isPermissionGranted" }
    WorkshopApi.instance = Proxy.newProxyInstance(WorkshopApi::class.java.classLoader,
        arrayOf(WorkshopApi::class.java)) { _, method, _ -> if (method.name == "getManager") manager else null } as WorkshopApi

    val audio = Files.write(root.resolve("current.wav"), ByteArray(70_000) { (it % 251).toByte() })
    val different = Files.write(root.resolve("same-title.wav"), ByteArray(70_000) { ((it + 1) % 251).toByte() })
    val commonHash = checkNotNull(AudioFingerprint.compute(audio))
    val differentHash = checkNotNull(AudioFingerprint.compute(different))
    val database = root.resolve("spw.db")
    SqliteDriver.openReadWrite(database).use { connection ->
        connection.createStatement().use {
            it.executeUpdate("CREATE TABLE Track (id TEXT PRIMARY KEY, title TEXT, artist TEXT, album TEXT, albumArtist TEXT, duration INTEGER, path TEXT)")
            it.executeUpdate("CREATE TABLE Listen (id TEXT PRIMARY KEY, trackId TEXT, startTime INTEGER, duration INTEGER)")
        }
    }
    fun insertTrack(id: String, path: Path) {
        SqliteDriver.openReadWrite(database).use { connection ->
            connection.prepareStatement("INSERT INTO Track VALUES (?, '当前曲库标题', '歌手', '专辑', '', 201001, ?)").use {
                it.setString(1, id)
                it.setString(2, path.toString())
                it.executeUpdate()
            }
        }
    }
    insertTrack("current-id", audio)
    StatsStore.initialize(PluginState.pluginPath)
    val scanner = TrackFingerprintIndex(this)
    val library = "03eb8973-51bc-4625-8c30-4d79937e08ed"
    val date = LocalDate.of(2026, 11, 1)
    val time = Instant.parse("2026-11-01T10:00:00Z").toEpochMilli()
    fun event(id: String, length: Long, fingerprint: String, offset: Long, path: String = "") =
        ListeningEvent(id, TrackMeta(id, "旧标题", "", "", "", length, path),
            listOf(ListeningSpan(time + offset, 100_500)), libraryId = library, audioFingerprint = fingerprint)
    val near = event("old", 200_999, commonHash, 0)
    val moved = event("moved", 200_999, commonHash, 1_000_000, root.resolve("missing.wav").toString())
    val tooFar = event("duration-conflict", 205_000, commonHash, 2_000_000)
    val titleMatch = event("same-title", 201_001, differentHash, 3_000_000)
        .let { it.copy(track = it.track.copy(title = "当前曲库标题")) }
    val backup = root.resolve("history.spwstats.gz")
    BackupCodec.writeAtomic(backup, BackupBundle(listOf(near, moved, tooFar, titleMatch)))
    BackupService.importFile(backup)

    try {
        val snapshot = checkNotNull(scanner.scan(database))
        val stats = StatsStore.load(snapshot)
        check(stats.error == null) { stats.error.orEmpty() }
        check(stats.tracks.getValue("current-id").title == "当前曲库标题")
        check(stats.playCount("current-id") == 2 && stats.listeningMillisByTrack()["current-id"] == 201_000L)
        check("$library:duration-conflict" in stats.tracks && "$library:same-title" in stats.tracks)
        check(stats.events.single { it.id == near.id } == near)
        check(stats.events.single { it.id == moved.id } == moved)
        val details = ListeningDetailsCalculator.calculate(stats, ChartBucket("", "", stats.millisOn(date),
            date, date, null), ZoneOffset.UTC)
        check(details.rows.single { it.track.id == "current-id" }.millis == 201_000L)
        val exported = root.resolve("roundtrip.spwstats.gz")
        BackupService.exportFile(exported, stats)
        check(BackupCodec.read(exported).events.single { it.id == moved.id } == moved)

        insertTrack("duplicate-id", Files.copy(audio, root.resolve("duplicate.wav")))
        val ambiguous = StatsStore.load(checkNotNull(scanner.scan(database)))
        check("current-id" !in ambiguous.tracks && "duplicate-id" !in ambiguous.tracks)
        check("$library:old" in ambiguous.tracks && ambiguous.events.single { it.id == near.id } == near)
    } finally {
        LiveStore.close()
        HostDatabase.close()
    }
    println("PASS exact fingerprint identity rebinding, duration gate, read-only backups, and duplicate ambiguity")
}
