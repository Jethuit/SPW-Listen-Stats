@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.BackupBundle
import com.jethuit.spw.listenstats.data.BackupCodec
import com.jethuit.spw.listenstats.data.BackupService
import com.jethuit.spw.listenstats.data.LiveSession
import com.jethuit.spw.listenstats.data.LiveStore
import com.jethuit.spw.listenstats.data.ListeningEvent
import com.jethuit.spw.listenstats.data.ListeningSpan
import com.jethuit.spw.listenstats.data.StatsStore
import com.jethuit.spw.listenstats.data.StatisticsStart
import com.jethuit.spw.listenstats.data.TrackMeta
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant

private fun exec(connection: java.sql.Connection, sql: String) {
    connection.createStatement().use { it.executeUpdate(sql) }
}

private fun allowLibraryRead() {
    val manager = Proxy.newProxyInstance(
        WorkshopApi.Manager::class.java.classLoader,
        arrayOf(WorkshopApi.Manager::class.java)
    ) { _, method, _ -> if (method.name == "isPermissionGranted") true else null }
    WorkshopApi.instance = Proxy.newProxyInstance(
        WorkshopApi::class.java.classLoader,
        arrayOf(WorkshopApi::class.java)
    ) { _, method, _ -> if (method.name == "getManager") manager else null } as WorkshopApi
}

fun main(args: Array<String>) {
    Class.forName("org.sqlite.JDBC")
    val root = Path.of(args.single()).resolve("snapshot-cache")
    Files.createDirectories(root)
    val pluginPath = root.resolve("workshop/plugins/listenstats")
    val database = root.resolve("spw.db")
    val start = Instant.parse("2026-10-31T00:00:00Z").toEpochMilli()
    val hostTrack = TrackMeta("host-track", "宿主歌曲", "歌手", "专辑", "", 10_000)
    DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
        exec(connection, "CREATE TABLE Track (id TEXT PRIMARY KEY, title TEXT, artist TEXT, album TEXT, albumArtist TEXT, duration INTEGER)")
        exec(connection, "CREATE TABLE Listen (id TEXT PRIMARY KEY, trackId TEXT, startTime INTEGER, duration INTEGER)")
        exec(connection, "INSERT INTO Track VALUES ('host-track', '宿主歌曲', '歌手', '专辑', '', 10000)")
        exec(connection, "INSERT INTO Listen VALUES ('host-row', 'host-track', ${start}, 6000)")
    }

    PluginState.pluginPath = pluginPath.toString()
    PluginState.pluginId = "com.jethuit.spw.listenstats"
    allowLibraryRead()
    LiveStore.load()
    StatsStore.initialize(pluginPath.toString())

    val first = StatsStore.load()
    val unchanged = StatsStore.load()
    check(unchanged === first) { "unchanged inputs should reuse the merged snapshot" }
    check(unchanged.loadedAt == first.loadedAt) { "reused snapshot should keep loadedAt" }

    val media = Files.createTempFile(root, "live-track", ".m4a")
    val liveTrack = TrackMeta("live-track", "实时歌曲", "歌手", "专辑", "", 10_000,
        media.toString())
    LiveStore.upsert(LiveSession("live-session", liveTrack.id, start + 20_000, 6_000,
        liveTrack.title, liveTrack.artist, liveTrack.album, liveTrack.albumArtist,
        liveTrack.durationMs, finalized = true,
        spans = mutableListOf(ListeningSpan(start + 20_000, 6_000)), path = media.toString()))
    val afterLive = StatsStore.load()
    check(afterLive !== first && afterLive.events.any { it.track.id == liveTrack.id }) {
        "live input changes should invalidate the merged snapshot"
    }
    check(StatsStore.load() === afterLive) { "unchanged live input should reuse the new snapshot" }
    Files.delete(media)
    val afterHidden = StatsStore.load()
    check(afterHidden !== afterLive && afterHidden.events.none { it.track.id == liveTrack.id }) {
        "track visibility changes should invalidate the merged snapshot"
    }

    val importedMedia = Files.createTempFile(root, "imported-track", ".m4a")
    val importedTrack = TrackMeta("imported-track", "导入歌曲", "歌手", "专辑", "", 10_000, importedMedia.toString())
    val importedFile = com.jethuit.spw.listenstats.data.DataFiles.directory().resolve("imported.json")
    Files.createDirectories(importedFile.parent)
    Files.writeString(importedFile, BackupCodec.encode(BackupBundle(listOf(
        ListeningEvent("imported-event", importedTrack,
            listOf(ListeningSpan(start + 40_000, 6_000)))
    ))))
    val afterImport = StatsStore.load()
    check(afterImport !== afterLive && afterImport.events.any { it.track.id == importedTrack.id }) {
        "imported backup changes should invalidate the merged snapshot"
    }

    Files.delete(importedMedia)
    check(StatsStore.load().events.none { it.track.id == importedTrack.id })
    Files.createFile(importedMedia)
    check(StatsStore.load().events.any { it.track.id == importedTrack.id })

    DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
        exec(connection, "INSERT INTO Listen VALUES ('host-row-2', 'host-track', ${start + 60_000}, 7000)")
    }
    val afterHost = StatsStore.load()
    check(afterHost !== afterImport && afterHost.listens.size == 2) {
        "host database changes should invalidate the merged snapshot"
    }

    // Mutate the live input after aggregation, before the result is published to the cache.
    val concurrent = LiveStore.snapshot().single().copy(id = "concurrent", path = "",
        startTimeMs = start + 100_000, spans = mutableListOf(ListeningSpan(start + 100_000, 6000)))
    var inserted = false
    StatsStore.initialize(pluginPath.toString())
    com.jethuit.spw.listenstats.data.PerformanceProbe.sink = { stage, _ ->
        if (stage == "LiveStore.merge" && !inserted) {
            LiveStore.upsert(concurrent)
            inserted = true
        }
    }
    try {
        val prior = StatsStore.load()
        check(inserted && prior.events.none { it.id == "live:concurrent" })
        check(StatsStore.load().events.any { it.id == "live:concurrent" })
    } finally { com.jethuit.spw.listenstats.data.PerformanceProbe.sink = null }

    // Hold the writer during its first save. Later requests must accept updates and persist the newest state.
    val writing = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    com.jethuit.spw.listenstats.data.PerformanceProbe.counterSink = { stage ->
        if (stage == "DataFiles.sourceId" && Thread.currentThread().name == "ListenStats-Storage") {
            writing.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
    }
    try {
        LiveStore.requestSave()
        check(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
        LiveStore.upsert(concurrent.copy(title = "intermediate"))
        LiveStore.requestSave()
        LiveStore.upsert(concurrent.copy(title = "final"))
        LiveStore.requestSave()
    } finally {
        release.countDown()
        com.jethuit.spw.listenstats.data.PerformanceProbe.counterSink = null
    }
    LiveStore.load()
    check(LiveStore.snapshot().single { it.id == concurrent.id }.title == "final")
    // Make the SQLite target a directory to force a real storage write failure on synthetic data.
    val target = com.jethuit.spw.listenstats.data.DataFiles.directory().resolve("listen-stats.db")
    val session = com.jethuit.spw.listenstats.data.StatsSnapshotSession(read = StatsStore::load,
        preferences = { com.jethuit.spw.listenstats.DisplayPreferences() })
    kotlinx.coroutines.runBlocking {
        session.load()
        LiveStore.close()
        Files.deleteIfExists(target)
        Files.deleteIfExists(target.resolveSibling("listen-stats.db-wal"))
        Files.deleteIfExists(target.resolveSibling("listen-stats.db-shm"))
        Files.createDirectory(target)
        LiveStore.upsert(concurrent.copy(id = "not-yet-saved"))
        LiveStore.save()
        val latest = session.load().data
        check(latest.error == null && latest.storageWarning != null)
        val output = root.resolve("memory-backup.json")
        com.jethuit.spw.listenstats.data.BackupService.exportFile(output, latest)
        check(BackupCodec.read(output).events.any { it.id == "live:not-yet-saved" })
        Files.delete(target)
        LiveStore.save()
        val beforeReset = session.load().data
        check(beforeReset.storageWarning == null)
        // The boundary falls four seconds into the final seven-second host row.
        val cutoff = start + 64_000
        session.reset(cutoff)
        val reset = session.load(reuse = true).data
        check(reset.error == null && reset.statisticsStart == cutoff)
        val crossing = reset.events.single { it.track.id == hostTrack.id }
        check(crossing.spans == listOf(ListeningSpan(cutoff, 3_000L)))
        check(reset.playCount(hostTrack.id) == 0)
        check(reset.events.all { event -> event.spans.all { it.startMs >= cutoff } })
        check(reset.dailyMillis.values.sum() == reset.events.sumOf { it.durationMs })
        StatsStore.initialize(pluginPath.toString())
        check(StatsStore.load().dailyMillis == reset.dailyMillis)
        BackupService.exportFile(output, reset)
        val exported = BackupCodec.read(output)
        check(exported.events.none { it.track.id == importedTrack.id })
        check(exported.events.all { event -> event.spans.all { it.startMs >= cutoff } })
        val newerCutoff = start + 200_000
        session.reset(newerCutoff)
        val empty = session.load(reuse = true).data
        check(empty.events.isEmpty() && empty.dailyMillis.isEmpty() && empty.sortedTracks().isEmpty())

        val outdatedRestore = runCatching { session.restore(cutoff) }
        check(outdatedRestore.exceptionOrNull() is IllegalStateException)
        check(session.load(reuse = true).data === empty)

        val newSpan = ListeningSpan(newerCutoff + 1_000, 6_000)
        LiveStore.upsert(concurrent.copy(id = "after-reset", startTimeMs = newSpan.startMs,
            spans = mutableListOf(newSpan)))
        val afterReset = session.load().data
        check(afterReset.events.single().id == "live:after-reset")
        val savedImport = Files.readString(importedFile)
        val priorExport = Files.readString(output)
        session.restore(newerCutoff)
        val restored = session.load(reuse = true).data
        check(restored.error == null && restored.statisticsStart == 0L)
        check(restored.events.map { it.id }.toSet() == beforeReset.events.map { it.id }.toSet() + "live:after-reset")
        check(restored.dailyMillis.values.sum() == beforeReset.dailyMillis.values.sum() + newSpan.durationMs)
        check(restored.playCount(hostTrack.id) == beforeReset.playCount(hostTrack.id))
        check(!Files.exists(importedFile.resolveSibling("statistics-start.txt")))
        check(Files.readString(importedFile) == savedImport && Files.readString(output) == priorExport)
        check(runCatching { BackupService.exportFile(output, afterReset) }.isFailure)
        val restoredOutput = root.resolve("restored-backup.json")
        BackupService.exportFile(restoredOutput, restored)
        val restoredBackup = BackupCodec.read(restoredOutput)
        check(restoredBackup.events.map { it.id }.toSet() == restored.events.map { it.id }.toSet() + "live:live-session")
        StatsStore.initialize(pluginPath.toString())
        check(StatsStore.load().dailyMillis == restored.dailyMillis)

        val boundaryFile = importedFile.resolveSibling("statistics-start.txt")
        check(StatisticsStart.inspect() == null)
        Files.writeString(boundaryFile, cutoff.toString())
        check(StatisticsStart.read() == cutoff && Files.notExists(boundaryFile))
        com.jethuit.spw.listenstats.data.LocalStatsDb.close()
        check(StatisticsStart.read() == cutoff)
        session.restore(cutoff)
        for (bytes in listOf(byteArrayOf(), "0".toByteArray(), byteArrayOf(0xff.toByte()))) {
            Files.write(boundaryFile, bytes)
            val damaged = StatisticsStart.inspect()
            check(damaged is StatisticsStart.Boundary.Damaged)
            StatsStore.initialize(pluginPath.toString())
            check(session.load().data.error?.contains("恢复全部统计") == true)
            check(Files.readAllBytes(boundaryFile).contentEquals(bytes))
            session.restore(damaged)
            val recovered = session.load(reuse = true).data
            check(recovered.error == null && recovered.events == restored.events)
        }
        Files.write(boundaryFile, byteArrayOf(0xff.toByte()))
        val pending = checkNotNull(StatisticsStart.inspect())
        Files.write(boundaryFile, byteArrayOf(0xfe.toByte()))
        check(runCatching { session.restore(pending) }.exceptionOrNull() is IllegalStateException)
        check(Files.readAllBytes(boundaryFile).contentEquals(byteArrayOf(0xfe.toByte())))
        session.reset(newerCutoff)
        check(runCatching { session.restore(pending) }.exceptionOrNull() is IllegalStateException)
        check(StatisticsStart.read() == newerCutoff)
        session.restore(newerCutoff)
        check(StatisticsStart.inspect() == null)
        check(Files.readString(importedFile) == savedImport && Files.readString(output) == priorExport)
    }
    println("PASS merged snapshots invalidate on live, backup, host, reset, and restore changes")
}
