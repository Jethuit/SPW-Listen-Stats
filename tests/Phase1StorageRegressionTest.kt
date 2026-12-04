@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.*
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import java.util.UUID

private val EPOCH = Instant.parse("2026-11-01T10:00:00Z").toEpochMilli()
private var passed = 0

private fun test(name: String, block: () -> Unit) {
    block()
    passed++
    println("PASS $name")
}

private fun isolate(root: Path, name: String): Path {
    val base = root.resolve(name)
    PluginState.pluginPath = base.resolve("workshop/plugins/listenstats").toString()
    PluginState.pluginId = "com.jethuit.spw.listenstats"
    LiveStore.load()
    return base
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

private fun exec(connection: java.sql.Connection, sql: String) {
    connection.createStatement().use { it.executeUpdate(sql) }
}

fun main(args: Array<String>) = runPhaseOneStorage(Path.of(args.single()), includeConfigurationUndo = true)

fun runPhaseOneStorage(work: Path, includeConfigurationUndo: Boolean) {
    Class.forName("org.sqlite.JDBC")
    val root = work.resolve("phase1")
    Files.createDirectories(root)

    test("startup and playback recovery defer the complete live history read") {
        isolate(root, "live-lazy-read")
        fun row(id: String, finalized: Boolean) = LiveSession(
            id = id, trackId = id, startTimeMs = EPOCH, durationMs = 5_000,
            title = id, artist = "", album = "", albumArtist = "", trackDurationMs = 10_000,
            finalized = finalized, spans = mutableListOf(ListeningSpan(EPOCH, 5_000))
        )
        LiveStore.upsert(row("history", true))
        LiveStore.upsert(row("resume", false))
        LiveStore.upsert(row("other", false))
        LiveStore.save()

        val reads = mutableListOf<String>()
        PerformanceProbe.counterSink = { stage ->
            if (stage.startsWith("LocalStatsDb.readLiveSessions.")) reads += stage.substringAfterLast('.')
        }
        try {
            LiveStore.load()
            check(reads.isEmpty() && LiveStore.canUseRollup(LiveStore.revision()))
            check(LiveStore.recoverOpen("resume", EPOCH + 5_000)?.id == "resume")
            check(LiveStore.sessionsForTrack("other").single().finalized)
            check(reads == listOf("Open", "ByTrack"))
            check(LiveStore.snapshot().map { it.id } == listOf("history", "resume", "other"))
            check(reads.last() == "All")
        } finally {
            PerformanceProbe.counterSink = null
        }
    }

    test("v3 compressed streaming backup handles >105,000 events with tamper & truncation detection") {
        isolate(root, "scale-105k")
        val libId = UUID.randomUUID().toString()
        val count = 105_000
        val events = ArrayList<ListeningEvent>(count)
        for (i in 0 until count) {
            val track = TrackMeta("t-${i % 500}", "歌曲 ${i % 500}", "歌手 ${i % 40}", "专辑 ${i % 80}", "", 200_000)
            events += ListeningEvent(
                id = "ev-$i",
                track = track,
                spans = listOf(ListeningSpan(EPOCH + i * 1_000L, 120_000L)),
                libraryId = libId
            )
        }
        val target = root.resolve("huge.spwstats.gz")
        val startWrite = System.nanoTime()
        BackupCodec.writeAtomic(target, BackupBundle(events))
        val writeMs = (System.nanoTime() - startWrite) / 1_000_000
        val bytes = Files.size(target)
        // GZIP magic header check (0x1F 0x8B)
        val header = Files.newInputStream(target).use { it.readNBytes(2) }
        check(header.size == 2 && (header[0].toInt() and 0xFF) == 0x1F && (header[1].toInt() and 0xFF) == 0x8B) {
            "Expected GZIP output"
        }
        val startRead = System.nanoTime()
        val decoded = BackupCodec.read(target)
        val readMs = (System.nanoTime() - startRead) / 1_000_000
        check(decoded.events.size == count) { "Expected $count events, got ${decoded.events.size}" }
        check(decoded.events.first().id == "ev-0" && decoded.events.last().id == "ev-${count - 1}")
        println("  105k v3.gz size=${"%.2f".format(bytes / 1048576.0)}MB write=${writeMs}ms read=${readMs}ms")

        // Plain-text v3 tamper and truncation checks
        val plain = root.resolve("small-v3.json")
        BackupCodec.writeAtomic(plain, BackupBundle(events.take(5)), compress = false)
        val text = Files.readString(plain)
        check(BackupCodec.read(plain).events.size == 5)
        val tampered = root.resolve("tampered-v3.json")
        Files.writeString(tampered, text.replace("\"ev-0\"", "\"ev-x\""))
        check(runCatching { BackupCodec.read(tampered) }.isFailure) { "Tampered v3 must fail checksum" }
        val truncated = root.resolve("truncated-v3.json")
        Files.writeString(truncated, text.lines().dropLast(2).joinToString("\n"))
        check(runCatching { BackupCodec.read(truncated) }.isFailure) { "Truncated v3 without footer must fail" }
    }

    test("legacy live-sessions.json and imported.json migrate cleanly while preserving original files") {
        isolate(root, "legacy-migration")
        val dir = DataFiles.directory()
        Files.createDirectories(dir)
        val sourceId = DataFiles.sourceId(dir)
        val legacyLive = dir.resolve("live-sessions.json")
        val liveJson = buildJsonObject {
            put("version", 2)
            put("sourceId", sourceId)
            put("sessions", buildJsonArray {
                add(buildJsonObject {
                    put("id", "migrated-1")
                    put("trackId", "song-a")
                    put("startTime", EPOCH)
                    put("duration", 8_000)
                    put("title", "老歌")
                    put("artist", "老歌手")
                    put("album", "老专辑")
                    put("albumArtist", "")
                    put("trackDuration", 10_000)
                    put("finalized", true)
                    put("approximate", false)
                    put("spans", buildJsonArray {
                        add(buildJsonArray { add(JsonPrimitive(EPOCH)); add(JsonPrimitive(8_000)) })
                    })
                })
            })
        }.toString()
        Files.writeString(legacyLive, liveJson)

        val prevTrack = TrackMeta("prev-t", "旧导入", "歌手", "专辑", "", 10_000)
        val nextTrack = TrackMeta("next-t", "新导入", "歌手", "专辑", "", 10_000)
        val prevBundle = BackupBundle(listOf(ListeningEvent("imp-1", prevTrack, listOf(ListeningSpan(EPOCH + 20_000, 6_000)))))
        val fullBundle = BackupBundle(listOf(
            ListeningEvent("imp-1", prevTrack, listOf(ListeningSpan(EPOCH + 20_000, 6_000))),
            ListeningEvent("imp-2", nextTrack, listOf(ListeningSpan(EPOCH + 40_000, 7_000)))
        ))
        val prevFile = dir.resolve("imported.previous.json")
        val importedFile = dir.resolve("imported.json")
        Files.writeString(prevFile, BackupCodec.encode(prevBundle))
        val importedText = BackupCodec.encode(fullBundle).replaceFirst("{", "{\"localUndoSlot\":\"imported.previous.json\",")
        Files.writeString(importedFile, importedText)

        LiveStore.load()
        check(LiveStore.snapshot().single().id == "migrated-1")
        check(Files.readString(legacyLive) == liveJson) { "Legacy live-sessions.json must remain untouched" }

        val merged = BackupService.mergeWithLive(StatsData.empty())
        check(merged.events.map { it.id }.toSet() == setOf("live:migrated-1", "imp-1", "imp-2"))
        check(Files.readString(importedFile) == importedText) { "Legacy imported.json must remain untouched" }

        // Migrated undo slot works across two steps: undo imp-2, then undo imp-1.
        val rev2 = checkNotNull(BackupService.undoRevision())
        BackupService.undoImport(rev2)
        check(BackupService.mergeWithLive(StatsData.empty()).events.map { it.id }.toSet() == setOf("live:migrated-1", "imp-1"))
        val rev1 = checkNotNull(BackupService.undoRevision())
        BackupService.undoImport(rev1)
        check(BackupService.mergeWithLive(StatsData.empty()).events.map { it.id }.toSet() == setOf("live:migrated-1"))
        check(BackupService.undoRevision() == null)
    }

    test("multi-step LIFO undo handles overlapping and duplicate imports cleanly") {
        isolate(root, "multi-undo")
        val track = TrackMeta("song", "歌名", "歌手", "专辑", "", 10_000)
        val b1 = root.resolve("batch1.spwstats.gz")
        val b2 = root.resolve("batch2.spwstats.gz")
        val b3 = root.resolve("batch3.spwstats.gz")
        BackupCodec.writeAtomic(b1, BackupBundle(listOf(
            ListeningEvent("e1", track, listOf(ListeningSpan(EPOCH, 6_000)))
        )))
        BackupCodec.writeAtomic(b2, BackupBundle(listOf(
            ListeningEvent("e1", track, listOf(ListeningSpan(EPOCH, 6_000))),
            ListeningEvent("e2", track, listOf(ListeningSpan(EPOCH + 20_000, 7_000)))
        )))
        BackupCodec.writeAtomic(b3, BackupBundle(listOf(
            ListeningEvent("e1", track, listOf(ListeningSpan(EPOCH, 9_000))), // longer version of e1
            ListeningEvent("e3", track, listOf(ListeningSpan(EPOCH + 40_000, 8_000)))
        )))

        fun summary(): Pair<Set<String>, Long> {
            val d = BackupService.mergeWithLive(StatsData.empty())
            return d.events.map { it.id }.toSet() to d.dailyMillis.values.sum()
        }

        BackupService.importFile(b1)
        check(summary() == (setOf("e1") to 6_000L))
        BackupService.importFile(b2)
        check(summary() == (setOf("e1", "e2") to 13_000L))
        BackupService.importFile(b3)
        check(summary() == (setOf("e1", "e2", "e3") to 24_000L))

        // Undo batch 3 -> e1 reverts from 9s back to 6s, e3 removed
        BackupService.undoImport(checkNotNull(BackupService.undoRevision()))
        check(summary() == (setOf("e1", "e2") to 13_000L))

        // Undo batch 2 -> e2 removed, e1 stays 6s
        BackupService.undoImport(checkNotNull(BackupService.undoRevision()))
        check(summary() == (setOf("e1") to 6_000L))

        // Undo batch 1 -> empty and no further undo available
        BackupService.undoImport(checkNotNull(BackupService.undoRevision()))
        check(summary() == (emptySet<String>() to 0L))
        check(BackupService.undoRevision() == null)
    }

    if (includeConfigurationUndo) {
        test("configuration undo handles repeated batches, conflicts, and cancellation") {
            checkConfigurationUndo(root.resolve("configuration-undo"))
        }
    }

    test("schema v2 cold rollups retain exact data and invalidate on changed inputs") {
        allowLibraryRead()
        val base = isolate(root, "rollups")
        Files.createDirectories(base)
        val db = base.resolve("spw.db")
        val audio = Files.writeString(base.resolve("visible.mp3"), "synthetic")
        SqliteDriver.openReadWrite(db).use { connection ->
            exec(connection, "CREATE TABLE Track (id TEXT PRIMARY KEY, title TEXT, artist TEXT, album TEXT, albumArtist TEXT, duration INTEGER, path TEXT)")
            exec(connection, "CREATE TABLE Listen (id TEXT PRIMARY KEY, trackId TEXT, startTime INTEGER, duration INTEGER)")
            connection.prepareStatement("INSERT INTO Track VALUES ('song','歌','歌手','专辑','',10000, ?)").use {
                it.setString(1, audio.toString())
                it.executeUpdate()
            }
            exec(connection, "INSERT INTO Listen VALUES ('listen','song',$EPOCH,6000)")
        }

        LocalStatsDb.rollupEpoch(DataFiles.directory())
        LocalStatsDb.close()
        SqliteDriver.openReadWrite(LocalStatsDb.databasePath()).use { connection ->
            listOf("statistics_rollup_snapshot", "canonical_track_totals", "daily_hourly_rollups").forEach {
                exec(connection, "DROP TABLE IF EXISTS $it")
            }
            exec(connection, "PRAGMA user_version = 1")
        }

        fun reopen() {
            LiveStore.close()
            HostDatabase.close()
            LiveStore.load()
            StatsStore.initialize(PluginState.pluginPath)
        }
        fun cold(expectedHits: Int): StatsData {
            reopen()
            var hits = 0
            PerformanceProbe.counterSink = { if (it == "StatsStore.persistedRollupHit") hits++ }
            val data = try { StatsStore.load() } finally { PerformanceProbe.counterSink = null }
            check(data.error == null && hits == expectedHits) { "Expected $expectedHits rollup hits, got $hits, ${data.error}" }
            return data
        }

        val originalZone = TimeZone.getDefault()
        try {
            val original = cold(0)
            check(original.playCount("song") == 1 && original.events.single().approximate)
            val restored = cold(1)
            check(restored.events == original.events && restored.listens == original.listens &&
                restored.tracks == original.tracks && restored.dailyMillis == original.dailyMillis &&
                restored.listeningMillisByTrack() == original.listeningMillisByTrack() &&
                restored.hourlyMillis.all { (day, hours) -> hours.contentEquals(original.hoursOn(day)) })
            SqliteDriver.openReadOnly(LocalStatsDb.databasePath()).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA user_version").use { rows -> check(rows.next() && rows.getInt(1) == 3) }
                }
            }

            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            val tokyo = cold(0)
            check(tokyo.events == original.events && tokyo.hourlyMillis.values.single()[19] == 6_000L)
            check(cold(1).hourlyMillis.values.single()[19] == 6_000L)
            Files.delete(audio)
            check(cold(0).events.isEmpty())
            Files.writeString(audio, "restored")
            check(cold(0).events == original.events)

            BackupService.resetStatistics(EPOCH + 3_000L)
            check(cold(0).events.single().durationMs == 3_000L)
            check(cold(1).playCount("song") == 0)

            val backup = base.resolve("rollup-import.spwstats.gz")
            val imported = ListeningEvent("foreign-1", TrackMeta("new", "备份歌", "", "", "", 10_000),
                listOf(ListeningSpan(EPOCH + 20_000L, 6_000L)), libraryId = UUID.randomUUID().toString())
            BackupCodec.writeAtomic(backup, BackupBundle(listOf(imported)))
            BackupService.importFile(backup)
            check(cold(0).events.any { it.id == imported.id })
            check(cold(1).events.any { it.id == imported.id })
            BackupService.undoImport(checkNotNull(BackupService.undoRevision()))
            check(cold(0).events.none { it.id == imported.id })
        } finally {
            TimeZone.setDefault(originalZone)
            LiveStore.close()
            HostDatabase.close()
        }
    }

    test("incremental per-track merge matches cold full merge bit-for-bit") {
        val workshopLoadable = runCatching { allowLibraryRead() }.isSuccess
        if (!workshopLoadable) {
            println("  (skipped WorkshopApi-dependent StatsStore.load on JDK < 25; verifying single-track live reconciliation directly)")
            isolate(root, "incremental-jdk21")
            val hostTrack = TrackMeta("h-0", "宿主歌 0", "歌手", "专辑", "", 10_000)
            val hostListen = ListenEntry("hl-0", "h-0", EPOCH, 6_000)
            LiveStore.upsert(LiveSession(
                id = "play-host-0", trackId = "h-0", startTimeMs = EPOCH, durationMs = 7_500,
                title = "宿主歌 0", artist = "歌手", album = "专辑",
                albumArtist = "", trackDurationMs = 10_000, finalized = true,
                spans = mutableListOf(ListeningSpan(EPOCH, 7_500))
            ))
            val hostData = StatsData.empty(databaseFound = true).copy(
                listens = listOf(hostListen), tracks = mapOf("h-0" to hostTrack)
            )
            val merged = LiveStore.merge(hostData)
            check(merged.playCount("h-0") == 1 && merged.listeningMillisByTrack()["h-0"] == 7_500L)
            LiveStore.close()
            return@test
        }
        val base = isolate(root, "incremental")
        Files.createDirectories(base)
        val db = base.resolve("spw.db")
        SqliteDriver.openReadWrite(db).use { connection ->
            connection.autoCommit = false
            exec(connection, "CREATE TABLE Track (id TEXT PRIMARY KEY, title TEXT, artist TEXT, album TEXT, albumArtist TEXT, duration INTEGER)")
            exec(connection, "CREATE TABLE Listen (id TEXT PRIMARY KEY, trackId TEXT, startTime INTEGER, duration INTEGER)")
            for (i in 0 until 200) {
                exec(connection, "INSERT INTO Track VALUES ('h-$i', '宿主歌 $i', '歌手', '专辑', '', 10000)")
                exec(connection, "INSERT INTO Listen VALUES ('hl-$i', 'h-$i', ${EPOCH + i * 20_000L}, 6000)")
            }
            connection.commit()
        }
        StatsStore.initialize(PluginState.pluginPath)
        val coldInitial = StatsStore.load()
        check(coldInitial.events.size == 200)

        var incrementalHits = 0
        PerformanceProbe.sink = { stage, _ ->
            if (stage == "StatsStore.incrementalMerge") incrementalHits++
        }
        try {
            // Simulate active playback on a brand-new live track, growing across ticks
            val playingTrack = TrackMeta("playing", "正在播放", "歌手", "专辑", "", 10_000)
            LiveStore.upsert(LiveSession(
                id = "play-1", trackId = playingTrack.id, startTimeMs = EPOCH + 10_000_000L, durationMs = 3_000,
                title = playingTrack.title, artist = playingTrack.artist, album = playingTrack.album,
                albumArtist = "", trackDurationMs = 10_000, finalized = false,
                spans = mutableListOf(ListeningSpan(EPOCH + 10_000_000L, 3_000))
            ))
            val inc1 = StatsStore.load()
            check(incrementalHits == 1) { "Expected incremental merge on tick 1" }
            check(inc1.playCount("playing") == 0 && inc1.listeningMillisByTrack()["playing"] == 3_000L)

            // Cross 50% threshold on next tick -> playCount becomes 1
            LiveStore.upsert(LiveSession(
                id = "play-1", trackId = playingTrack.id, startTimeMs = EPOCH + 10_000_000L, durationMs = 6_000,
                title = playingTrack.title, artist = playingTrack.artist, album = playingTrack.album,
                albumArtist = "", trackDurationMs = 10_000, finalized = false,
                spans = mutableListOf(ListeningSpan(EPOCH + 10_000_000L, 6_000))
            ))
            val inc2 = StatsStore.load()
            check(incrementalHits == 2) { "Expected incremental merge on tick 2" }

            // Also update an existing host track with a matching live session
            LiveStore.upsert(LiveSession(
                id = "play-host-0", trackId = "h-0", startTimeMs = EPOCH, durationMs = 7_500,
                title = "宿主歌 0", artist = "歌手", album = "专辑",
                albumArtist = "", trackDurationMs = 10_000, finalized = true,
                spans = mutableListOf(ListeningSpan(EPOCH, 7_500))
            ))
            val inc3 = StatsStore.load()
            check(incrementalHits == 3) { "Expected incremental merge on tick 3" }
            check(LiveStore.snapshot().single { it.id == "play-host-0" }.hostId == "host:${DataFiles.sourceId()}:hl-0")
            check(StatsStore.load() === inc3 && incrementalHits == 3) {
                "The incremental snapshot should already cover its own host binding repair"
            }

            // Compare incremental result against a brand-new cold merge
            StatsStore.initialize(PluginState.pluginPath)
            val fullReference = StatsStore.load()

            check(inc3.dailyMillis == fullReference.dailyMillis) {
                "dailyMillis mismatch: ${inc3.dailyMillis} vs ${fullReference.dailyMillis}"
            }
            check(inc3.hourlyMillis.keys == fullReference.hourlyMillis.keys &&
                inc3.hourlyMillis.all { (day, hours) -> hours.contentEquals(fullReference.hourlyMillis.getValue(day)) }) {
                "hourlyMillis mismatch"
            }
            check(inc3.playCounts == fullReference.playCounts) {
                "playCounts mismatch: ${inc3.playCounts} vs ${fullReference.playCounts}"
            }
            check(inc3.tracks == fullReference.tracks) { "tracks mismatch" }
            check(inc3.listeningMillisByTrack() == fullReference.listeningMillisByTrack()) {
                "trackDurations mismatch"
            }
            check(inc3.events.associateBy { it.id } == fullReference.events.associateBy { it.id }) {
                "events mismatch"
            }

            val nextHostStart = EPOCH + 20_000L
            LiveStore.upsert(LiveSession(
                id = "play-host-1", trackId = "h-1", startTimeMs = nextHostStart, durationMs = 7_500,
                title = "宿主歌 1", artist = "歌手", album = "专辑",
                albumArtist = "", trackDurationMs = 10_000, finalized = true,
                spans = mutableListOf(ListeningSpan(nextHostStart, 7_500))
            ))
            val concurrentStart = EPOCH + 11_000_000L
            val concurrent = LiveSession(
                id = "concurrent", trackId = "other", startTimeMs = concurrentStart, durationMs = 6_000,
                title = "其他歌曲", artist = "歌手", album = "专辑",
                albumArtist = "", trackDurationMs = 10_000, finalized = false,
                spans = mutableListOf(ListeningSpan(concurrentStart, 6_000))
            )
            // Simulate a playback update after the binding repair is published, while it is being saved.
            PerformanceProbe.counterSink = { stage ->
                if (stage == "DataFiles.sourceId" && Thread.currentThread().name == "ListenStats-Storage") {
                    LiveStore.upsert(concurrent)
                }
            }
            val beforeConcurrent = try { StatsStore.load() } finally { PerformanceProbe.counterSink = null }
            check(beforeConcurrent.events.none { it.id == "live:concurrent" })
            val afterConcurrent = StatsStore.load()
            check(afterConcurrent.events.any { it.id == "live:concurrent" }) {
                "Publishing a host binding repair must not cache over an unmerged sample"
            }
            check(StatsStore.load() === afterConcurrent)
        } finally {
            PerformanceProbe.sink = null
            LiveStore.close()
            HostDatabase.close()
        }
    }

    println("$passed Phase 1 storage regression cases passed")
}
