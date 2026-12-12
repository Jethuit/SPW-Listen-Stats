@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.data.AudioFingerprint
import com.jethuit.spw.listenstats.data.BackupBundle
import com.jethuit.spw.listenstats.data.BackupCodec
import com.jethuit.spw.listenstats.data.BackupService
import com.jethuit.spw.listenstats.data.ChartBucket
import com.jethuit.spw.listenstats.data.CoverStore
import com.jethuit.spw.listenstats.data.HostDatabase
import com.jethuit.spw.listenstats.data.ListeningDetailsCalculator
import com.jethuit.spw.listenstats.data.ListeningEvent
import com.jethuit.spw.listenstats.data.ListeningSpan
import com.jethuit.spw.listenstats.data.LiveSession
import com.jethuit.spw.listenstats.data.LiveStore
import com.jethuit.spw.listenstats.data.PerformanceProbe
import com.jethuit.spw.listenstats.data.SqliteDriver
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.StatsSnapshotPreload
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsStore
import com.jethuit.spw.listenstats.data.TrackFingerprintIndex
import com.jethuit.spw.listenstats.data.TrackMeta
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

fun main(args: Array<String>) = checkFingerprintBridge(Path.of(args.single()))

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
    val ordinary = Files.write(root.resolve("ordinary.wav"), ByteArray(70_000) { ((it + 2) % 251).toByte() })
    val retainedAudio = Files.copy(audio, root.resolve("retained.wav"))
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
    insertTrack("ordinary-id", ordinary)
    StatsStore.initialize(PluginState.pluginPath)
    val scanner = TrackFingerprintIndex(this)
    val library = "03eb8973-51bc-4625-8c30-4d79937e08ed"
    val date = LocalDate.of(2026, 11, 1)
    val time = Instant.parse("2026-11-01T10:00:00Z").toEpochMilli()
    fun event(id: String, length: Long, fingerprint: String?, offset: Long, path: String = "") =
        ListeningEvent(id, TrackMeta(id, "旧标题", "", "", "", length, path),
            listOf(ListeningSpan(time + offset, 100_500)), libraryId = library, audioFingerprint = fingerprint)
    val near = event("old", 200_999, commonHash, 0)
    val moved = event("moved", 200_999, commonHash, 1_000_000, root.resolve("missing.wav").toString())
    val tooFar = event("duration-conflict", 205_000, commonHash, 2_000_000)
    val titleMatch = event("same-title", 201_001, differentHash, 3_000_000)
        .let { it.copy(track = it.track.copy(title = "当前曲库标题")) }
    val retained = event("retained", 200_999, null, 4_000_000, retainedAudio.toString())
    val backup = root.resolve("history.spwstats.gz")
    BackupCodec.writeAtomic(backup, BackupBundle(listOf(near, moved, tooFar, titleMatch, retained)))
    BackupService.importFile(backup)

    fun reopenStores() {
        LiveStore.close()
        HostDatabase.close()
        LiveStore.load()
        StatsStore.initialize(PluginState.pluginPath)
    }
    fun details(data: StatsData) = ListeningDetailsCalculator.calculate(data, ChartBucket("", "", data.millisOn(date),
        date, date, null), ZoneOffset.UTC)
    fun checkSameStatistics(actual: StatsData, expected: StatsData) {
        check(actual.error == null) { actual.error.orEmpty() }
        check(actual.bridgedTrackIds == expected.bridgedTrackIds && actual.tracks == expected.tracks)
        check(actual.playCounts == expected.playCounts && actual.listeningMillisByTrack() == expected.listeningMillisByTrack())
        check(actual.dailyMillis == expected.dailyMillis && actual.hourlyMillis.all { (day, hours) ->
            hours.contentEquals(expected.hoursOn(day))
        })
        check(actual.events.associateBy { it.id } == expected.events.associateBy { it.id })
        check(details(actual) == details(expected))
    }
    suspend fun preloadFromCachedFingerprints(expectRollup: Boolean): Pair<StatsData, TrackFingerprintIndex.Snapshot> {
        val restarting = TrackFingerprintIndex(this)
        val session = StatsSnapshotSession(read = { StatsStore.load(restarting.current) },
            preferences = { DisplayPreferences() })
        val preload = StatsSnapshotPreload(session, this, initialize = {},
            prepareFirstRead = { restarting.prepareCached({ database }, { true }) })
        val marks = mutableListOf<String>()
        PerformanceProbe.counterSink = { marks += it }
        try {
            preload.start()
            preload.awaitInitialRead()
        } finally {
            PerformanceProbe.counterSink = null
        }
        check("TrackFingerprintIndex.sample" !in marks) { "Startup opened audio payloads to compute fingerprints" }
        check(("StatsStore.persistedRollupHit" in marks) == expectRollup)
        if (expectRollup) check(marks.none { it == "LocalStatsDb.readLiveSessions.All" })
        return checkNotNull(session.latest).data to checkNotNull(restarting.current)
    }
    fun record(track: String, path: Path, started: Long, snapshot: TrackFingerprintIndex.Snapshot) {
        LiveStore.upsert(LiveSession(track, track, started, 120_000, "当前曲库标题", "歌手", "专辑", "",
            201_001, true, mutableListOf(ListeningSpan(started, 120_000)), path = path.toString()), snapshot)
        LiveStore.save()
    }

    try {
        val snapshot = checkNotNull(scanner.scan(database))
        val stats = StatsStore.load(snapshot)
        check(stats.error == null) { stats.error.orEmpty() }
        check(stats.tracks.getValue("current-id").title == "当前曲库标题")
        check(stats.playCount("current-id") == 3 && stats.listeningMillisByTrack()["current-id"] == 301_500L)
        check("$library:duration-conflict" in stats.tracks && "$library:same-title" in stats.tracks)
        check(stats.events.single { it.id == near.id } == near)
        check(stats.events.single { it.id == moved.id } == moved)
        check(details(stats).rows.single { it.track.id == "current-id" }.millis == 301_500L)
        val exported = root.resolve("roundtrip.spwstats.gz")
        BackupService.exportFile(exported, stats)
        check(BackupCodec.read(exported).events.single { it.id == moved.id } == moved)

        reopenStores()
        val (firstFrame) = preloadFromCachedFingerprints(expectRollup = true)
        checkSameStatistics(firstFrame, stats)
        check(firstFrame.sortedTracks().first().track.let { CoverStore.canLoad(it.id) && it.path == audio.toString() })
        val warmed = checkNotNull(scanner.scan(database))
        check(StatsStore.load(warmed) === firstFrame) { "The unchanged background scan invalidated startup statistics" }

        var incrementalMerges = 0
        PerformanceProbe.sink = { stage, _ -> if (stage == "StatsStore.incrementalMerge") incrementalMerges++ }
        val incremental = try {
            record("ordinary-id", ordinary, time + 5_000_000, warmed)
            StatsStore.load(warmed)
        } finally {
            PerformanceProbe.sink = null
        }
        check(incrementalMerges == 1 && incremental.playCount("ordinary-id") == 1)
        check(incremental.bridgedTrackIds == stats.bridgedTrackIds)
        reopenStores()
        val coldFull = StatsStore.load(warmed)
        checkSameStatistics(coldFull, incremental)
        println("PASS fingerprint rollup serves startup; unrelated playback stays incremental and matches a cold merge")

        // A retained file outside Track still participates in rollup validation even when it stays visible.
        val oldModified = Files.getLastModifiedTime(retainedAudio)
        Files.write(retainedAudio, Files.readAllBytes(different))
        Files.setLastModifiedTime(retainedAudio, FileTime.fromMillis(oldModified.toMillis() + 2_000))
        reopenStores()
        val (invalidated) = preloadFromCachedFingerprints(expectRollup = false)
        check(retained.id !in invalidated.bridgedTrackIds)
        val afterSampling = StatsStore.load(warmed)
        check(retained.id !in afterSampling.bridgedTrackIds && afterSampling.playCount("current-id") == 2)

        incrementalMerges = 0
        PerformanceProbe.sink = { stage, _ -> if (stage == "StatsStore.incrementalMerge") incrementalMerges++ }
        val targetChanged = try {
            record("current-id", audio, time + 6_000_000, warmed)
            StatsStore.load(warmed)
        } finally {
            PerformanceProbe.sink = null
        }
        check(incrementalMerges == 0 && targetChanged.playCount("current-id") == 3)

        insertTrack("duplicate-id", Files.copy(audio, root.resolve("duplicate.wav")))
        reopenStores()
        val (pendingDuplicate, partial) = preloadFromCachedFingerprints(expectRollup = false)
        check(!partial.complete && pendingDuplicate.bridgedTrackIds.isEmpty())
        val ambiguous = StatsStore.load(checkNotNull(scanner.scan(database)))
        check(ambiguous.playCount("current-id") == 1 && "duplicate-id" !in ambiguous.tracks)
        check("$library:old" in ambiguous.tracks && ambiguous.events.single { it.id == near.id } == near)

        val scanJob = Job()
        val intervals = Channel<Long>()
        val resumeScan = Channel<Unit>()
        val background = TrackFingerprintIndex(CoroutineScope(scanJob), waitForNextScan = { interval ->
            intervals.send(interval)
            resumeScan.receive()
        })
        var permitted = true
        suspend fun expectNext(seconds: Long) {
            resumeScan.send(Unit)
            check(intervals.receive() == seconds * 1000)
        }
        try {
            withTimeout(15_000) {
                background.prepareCached({ database }, { permitted })
                background.start({ database }, { permitted })
                check(intervals.receive() == 30_000L)
                for (seconds in listOf(30L, 60L, 120L, 240L, 300L, 300L)) expectNext(seconds)
                val stable = checkNotNull(background.current)
                Files.write(ordinary, byteArrayOf(4, 3, 2, 1))
                expectNext(30)
                check(background.current?.token != stable.token && background.current != null)
                expectNext(30)
                expectNext(60)
                insertTrack("added-id", different)
                expectNext(30)
                check("added-id" in checkNotNull(background.current).catalogIds)
                expectNext(30)
                expectNext(60)
                permitted = false
                expectNext(30)
                check(background.current == null)
                permitted = true
                expectNext(30)
                check(background.current != null)
            }
        } finally { scanJob.cancelAndJoin() }
        check(background.current == null)
        println("PASS full scans back off to five minutes and reset after audio, catalog or permission changes")
    } finally {
        LiveStore.close()
        HostDatabase.close()
    }
    println("PASS exact fingerprint identity rebinding, duration gate, read-only backups, and duplicate ambiguity")
}
