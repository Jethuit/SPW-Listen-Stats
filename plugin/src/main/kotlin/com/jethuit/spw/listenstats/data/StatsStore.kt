package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginSession
import com.jethuit.spw.listenstats.PluginState
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId
import java.time.zone.ZoneRulesProvider

object StatsStore {
    private const val MAX_INCREMENTAL_TRACKS = 8

    private class SessionCache(val pluginPath: String?, @Volatile var databasePath: Path?) {
        val lock = Any()
        var merge: MergeCache? = null
    }

    @Volatile private var current = SessionCache(null, null)

    /**
     * Lazily built per-track indexes supporting O(track-events) incremental refreshes while
     * music is actively playing, without paying extra indexing cost on a single cold load.
     */
    private class TrackIndex(
        val hostListensByTrack: Map<String, List<ListenEntry>>,
        val eventsByTrack: Map<String, List<ListeningEvent>>,
        val importedByTrack: Map<String, List<ListeningEvent>>,
        val importedAliasToTrack: Map<String, String>,
        val hasImportedCrossTrackAliases: Boolean
    )

    private class MergeCache(
        val host: StatsData,
        val backupRevision: Long,
        val liveRevision: Long,
        val statisticsStart: Long,
        val zone: ZoneId,
        val sourceId: String,
        val visibility: TrackVisibility.Snapshot,
        val fingerprints: TrackFingerprintIndex.Snapshot?,
        val preLegacyData: StatsData,
        val visibleLegacy: LegacyTotals,
        val data: StatsData,
        val fingerprintFiles: Map<String, TrackFingerprintIndex.FileStamp?>,
        val awaitingFingerprintSample: Boolean = false,
        val importWarning: String? = null,
        val bridgedTargets: Set<String> = preLegacyData.bridgedTrackIds.values.toSet(),
        var trackIndex: TrackIndex? = null
    )

    fun initialize(pluginPath: String?) {
        val databasePath = resolveDatabasePath(pluginPath)
        BackupService.releaseSnapshot()
        current = SessionCache(pluginPath, databasePath)
        PluginLog.info("listening database path: $databasePath")
    }

    fun load(): StatsData = load(PluginSession.current?.fingerprints?.current)

    internal fun load(fingerprints: TrackFingerprintIndex.Snapshot?): StatsData =
        PerformanceProbe.measure("StatsStore.load") { loadInternal(current, fingerprints) }

    internal fun hostPath(): Path? = hostPath(current)

    private fun hostPath(session: SessionCache): Path? = session.databasePath?.takeIf { Files.isRegularFile(it) }
        ?: resolveDatabasePath(session.pluginPath ?: PluginState.pluginPath)

    fun hasLibraryAccess(): Boolean = runCatching {
        WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)
    }.getOrDefault(false)

    fun accessDenied(): StatsData = StatsData.empty(error = "请先授权曲库读取权限").copy(libraryAccessDenied = true)

    private fun loadInternal(session: SessionCache, fingerprints: TrackFingerprintIndex.Snapshot?): StatsData {
        if (!hasLibraryAccess()) {
            synchronized(session.lock) { session.merge = null }
            return accessDenied()
        }
        val path = hostPath(session)
        if (path == null) {
            synchronized(session.lock) { session.merge = null }
            return StatsData.empty(error = "无法定位播放器数据目录")
        }
        session.databasePath = path
        val host = HostDatabase.load(path, aggregate = false)
        val backupRevision = BackupService.revision()
        val liveRevision = LiveStore.revision()
        val visibility = TrackVisibility.Snapshot()
        val zone = ZoneId.systemDefault()
        val cached = synchronized(session.lock) { session.merge }
        val sameFingerprintIndex = cached?.fingerprints?.token == fingerprints?.token &&
            cached?.fingerprints?.complete == fingerprints?.complete &&
            (cached?.fingerprints?.filesUnchanged() ?: true) &&
            (cached == null || ((!cached.awaitingFingerprintSample || fingerprints?.cachedOnly == true) &&
                TrackFingerprintIndex.filesUnchanged(cached.fingerprintFiles)))

        if (cached != null && cached.host === host && cached.backupRevision == backupRevision &&
            cached.liveRevision == liveRevision && cached.zone == zone && sameFingerprintIndex &&
            visibility.matches(cached.visibility)) {
            return cached.data
        }

        return try {
            val start = StatisticsStart.read()
            val sourceId = DataFiles.sourceId()
            val bridge = fingerprints?.takeIf { it.complete }?.let { TrackIdentityBridge(it, sourceId, visibility::isVisible) }
            // Fast incremental path when only a small set of live tracks changed during playback.
            if (cached != null && cached.host === host && cached.backupRevision == backupRevision &&
                cached.statisticsStart == start && cached.zone == zone && cached.sourceId == sourceId &&
                sameFingerprintIndex && visibility.matches(cached.visibility)) {
                val changedTracks = LiveStore.changedTracksSince(cached.liveRevision)
                if (changedTracks != null && changedTracks.size <= MAX_INCREMENTAL_TRACKS &&
                    changedTracks.none { it in cached.bridgedTargets } &&
                    (fingerprints == null || changedTracks.all { it in fingerprints.catalogIds })) {
                    val incremental = PerformanceProbe.measure("StatsStore.incrementalMerge") {
                        applyIncrementalUpdate(cached, changedTracks, host, backupRevision, liveRevision, visibility, fingerprints)
                    }
                    if (incremental != null) {
                        synchronized(session.lock) { session.merge = incremental }
                        return incremental.data
                    }
                }
            }

            val base = if (start == 0L) host else host.copy(statisticsStart = start)
            val directory = DataFiles.directory()
            val rollupInputsChanged = cached == null || cached.host !== host || cached.backupRevision != backupRevision ||
                cached.zone != zone || cached.sourceId != sourceId || !sameFingerprintIndex || !visibility.matches(cached.visibility)
            val rollupKey = if (rollupInputsChanged && fingerprints?.complete != false) {
                tryRollup("checking rollup inputs") {
                    val digest = HostDatabase.snapshotDigest(path, host) ?: return@tryRollup null
                    if (!LiveStore.canUseRollup(liveRevision) || !BackupService.prepareRollupInputs(backupRevision)) {
                        return@tryRollup null
                    }
                    val epoch = LocalStatsDb.rollupEpoch(directory) ?: return@tryRollup null
                    val zoneVersion = if (zone.rules.isFixedOffset) zone.rules.getOffset(java.time.Instant.EPOCH).id
                    else ZoneRulesProvider.getVersions(zone.id).lastKey()
                    StatisticsRollups.Key(digest, epoch, sourceId, "${zone.id}/$zoneVersion", start, fingerprints?.token)
                }
            } else null
            if (rollupKey != null) {
                val rollupVisibility = TrackVisibility.Snapshot()
                val restored = tryRollup("reading rollup") {
                    LocalStatsDb.readRollup(directory, rollupKey)?.takeIf { (snapshot, _) ->
                        rollupVisibility.matches(snapshot.visibility) &&
                            TrackFingerprintIndex.filesUnchanged(snapshot.fingerprintFiles) && LiveStore.canUseRollup(liveRevision) &&
                            BackupService.revision() == backupRevision
                    }
                }
                if (restored != null) {
                    val (snapshot, legacy) = restored
                    val preLegacy = snapshot.restore(base, rollupVisibility)
                    val result = publishFullMerge(session, host, backupRevision, liveRevision, zone, sourceId,
                        rollupVisibility, fingerprints, preLegacy, visibleLegacy(legacy, start, rollupVisibility),
                        fingerprintFiles = snapshot.fingerprintFiles)
                    PerformanceProbe.mark("StatsStore.persistedRollupHit")
                    return result
                }
            }
            val bundle = try {
                BackupService.importedBundle()
            } catch (failure: Exception) {
                PluginLog.error("reading imported backup failed", failure)
                val degraded = LiveStore.mergeWithRevision(base, importedEvents = emptyList(), trackVisible = visibility::isVisible,
                    liveRevision = liveRevision, zone = zone, bridge = bridge, fingerprints = fingerprints).data.copy(
                    error = listOfNotNull(base.error, "备份读取失败，原文件已保留：${failure.message}").joinToString("；"),
                    storageWarning = storageWarning(),
                    importedRevision = backupRevision
                )
                synchronized(session.lock) { session.merge = null }
                return degraded
            }
            val legacy = visibleLegacy(bundle.legacy, start, visibility)
            val (preLegacy, mergedLiveRevision) = LiveStore.mergeWithRevision(
                base, bundle.events, visibility::isVisible, liveRevision, zone, bridge, fingerprints
            )
            val evidence = bridge?.fileEvidence
            val checkedFiles = evidence?.checkedFiles().orEmpty()
            val stableEvidence = evidence?.stable != false
            val awaitingSample = evidence?.awaitingSample == true
            val result = publishFullMerge(session, host, backupRevision, mergedLiveRevision, zone, sourceId,
                visibility, fingerprints, preLegacy, legacy, checkedFiles, awaitingSample, stableEvidence, bundle.importWarning)
            if (current === session && rollupKey != null && result.error == null && bundle.skippedImportRows == 0 && stableEvidence && !awaitingSample) {
                tryRollup("writing rollup") {
                    // Fingerprint and host-ID repairs performed by the merge can advance the durable epoch.
                    val key = if (mergedLiveRevision == liveRevision) rollupKey else {
                        val repairedEpoch = LocalStatsDb.rollupEpoch(directory) ?: return@tryRollup
                        rollupKey.copy(epoch = repairedEpoch)
                    }
                    if (LiveStore.canUseRollup(mergedLiveRevision) && BackupService.revision() == backupRevision &&
                        fingerprints?.filesUnchanged() != false &&
                        TrackFingerprintIndex.filesUnchanged(checkedFiles)) {
                        LocalStatsDb.writeRollup(directory, key, StatisticsRollups.capture(preLegacy, visibility, checkedFiles))
                    }
                }
            }
            result
        } catch (failure: Exception) {
            PluginLog.error("loading statistics failed", failure)
            StatsData.empty(error = "统计数据读取失败：${failure.message}", databaseFound = host.databaseFound)
        }
    }

    private fun <T> tryRollup(action: String, operation: () -> T): T? = try {
        operation()
    } catch (failure: Exception) {
        PluginLog.error(action, failure)
        null
    }

    private fun visibleLegacy(legacy: LegacyTotals, start: Long, visibility: TrackVisibility.Snapshot): LegacyTotals {
        val clipped = legacy.since(start)
        val tracks = clipped.tracks.filterValues(visibility::isVisible)
        return clipped.copy(tracks = tracks, counts = clipped.counts.filterKeys { it in tracks })
    }

    private fun storageWarning(importWarning: String? = null): String? =
        listOfNotNull(LiveStore.storageError()?.let { "$it。可从更多操作导出当前统计。" }, importWarning)
            .joinToString(" ").ifEmpty { null }

    private fun publishFullMerge(
        session: SessionCache,
        host: StatsData,
        backupRevision: Long,
        liveRevision: Long,
        zone: ZoneId,
        sourceId: String,
        visibility: TrackVisibility.Snapshot,
        fingerprints: TrackFingerprintIndex.Snapshot?,
        preLegacy: StatsData,
        legacy: LegacyTotals,
        fingerprintFiles: Map<String, TrackFingerprintIndex.FileStamp?>,
        awaitingFingerprintSample: Boolean = false,
        stableEvidence: Boolean = true,
        importWarning: String? = null
    ): StatsData {
        val merged = BackupCodec.applyLegacy(preLegacy, legacy)
        val result = merged.copy(storageWarning = storageWarning(importWarning), importedRevision = backupRevision)
        synchronized(session.lock) {
            session.merge = if (result.error == null && stableEvidence) {
                MergeCache(host, backupRevision, liveRevision, preLegacy.statisticsStart, zone, sourceId,
                    visibility, fingerprints, preLegacy, legacy, result, fingerprintFiles, awaitingFingerprintSample, importWarning)
            } else null
        }
        return result
    }

    private fun applyIncrementalUpdate(
        cached: MergeCache,
        changedTracks: Set<String>,
        host: StatsData,
        backupRevision: Long,
        liveRevision: Long,
        visibility: TrackVisibility.Snapshot,
        fingerprints: TrackFingerprintIndex.Snapshot?
    ): MergeCache? {
        if (changedTracks.isEmpty()) {
            val updated = cached.data.copy(storageWarning = storageWarning(cached.importWarning), importedRevision = backupRevision)
            return MergeCache(
                host = cached.host,
                backupRevision = backupRevision,
                liveRevision = liveRevision,
                statisticsStart = cached.statisticsStart,
                zone = cached.zone,
                sourceId = cached.sourceId,
                visibility = visibility,
                fingerprints = cached.fingerprints,
                preLegacyData = cached.preLegacyData,
                visibleLegacy = cached.visibleLegacy,
                data = updated,
                fingerprintFiles = cached.fingerprintFiles,
                awaitingFingerprintSample = cached.awaitingFingerprintSample,
                importWarning = cached.importWarning,
                bridgedTargets = cached.bridgedTargets,
                trackIndex = cached.trackIndex
            )
        }

        val index = ensureTrackIndex(cached) ?: return null
        if (index.hasImportedCrossTrackAliases) return null

        val sourceId = cached.sourceId
        val zone = cached.zone
        val start = cached.statisticsStart
        val prev = cached.preLegacyData

        val hourly = linkedMapOf<LocalDate, LongArray>()
        val replacements = linkedMapOf<String, List<ListeningEvent>?>()
        val tracks = linkedMapOf<String, TrackMeta?>()
        val counts = linkedMapOf<String, Int?>()
        val durations = linkedMapOf<String, Long?>()
        var missing = prev.missingHostTrackIds
        var eventCount = prev.events.size
        var mergedLiveRevision = liveRevision

        for (trackId in changedTracks) {
            val rows = index.hostListensByTrack[trackId].orEmpty()
            val imported = index.importedByTrack[trackId].orEmpty()
            val track = host.tracks[trackId]
            val subset = host.copy(
                listens = rows,
                tracks = if (track == null) emptyMap() else mapOf(trackId to track),
                statisticsStart = start
            )
            // Use the same matching, metadata, clipping and counting pipeline as a cold read.
            val (updated, revision) = LiveStore.mergeWithRevision(
                subset, imported, visibility::isVisible, mergedLiveRevision, zone,
                fingerprints = fingerprints, trackScope = trackId
            )
            mergedLiveRevision = revision
            for (event in updated.events) {
                if (event.scopedTrackId(sourceId) != trackId) return null
                if (index.importedAliasToTrack[event.id]?.let { it != trackId } == true ||
                    event.aliases.any { alias -> index.importedAliasToTrack[alias]?.let { it != trackId } == true }) {
                    return null
                }
            }
            val old = index.eventsByTrack[trackId].orEmpty()
            for (event in old) {
                for (span in event.spans) {
                    TimeSplitter.forEachHour(span.startMs, span.durationMs, zone) { day, hour, millis ->
                        val hours = hourly.getOrPut(day) { prev.hoursOn(day).copyOf() }
                        hours[hour] -= millis
                    }
                }
            }
            for ((day, values) in updated.hourlyMillis) {
                val hours = hourly.getOrPut(day) { prev.hoursOn(day).copyOf() }
                for (hour in values.indices) hours[hour] += values[hour]
            }
            if ((trackId in missing) != (trackId in updated.missingHostTrackIds)) {
                missing = if (trackId in missing) missing - trackId else missing + trackId
            }
            replacements[trackId] = updated.events.ifEmpty { null }
            eventCount += updated.events.size - old.size
            tracks[trackId] = updated.tracks[trackId]
            counts[trackId] = updated.playCounts[trackId]
            durations[trackId] = updated.trackDurations[trackId]
        }
        if (hourly.values.any { hours -> hours.any { it < 0 } }) return null
        val hours = hourly.mapValues { (_, values) -> values.takeIf { it.any { ms -> ms > 0 } } }
        val groups = index.eventsByTrack.updated(replacements)
        val updatedPreLegacy = prev.copy(
            events = TrackEvents(groups, eventCount),
            dailyMillis = prev.dailyMillis.updated(hours.mapValues { it.value?.sum() }),
            hourlyMillis = prev.hourlyMillis.updated(hours),
            tracks = prev.tracks.updated(tracks),
            playCounts = prev.playCounts.updated(counts),
            missingHostTrackIds = missing,
            loadedAt = System.currentTimeMillis(),
            trackDurations = prev.trackDurations.updated(durations)
        )
        val merged = BackupCodec.updateLegacy(updatedPreLegacy, cached.data, cached.visibleLegacy, changedTracks, hours.keys)
        val result = merged.copy(storageWarning = storageWarning(cached.importWarning), importedRevision = backupRevision)
        val nextIndex = TrackIndex(index.hostListensByTrack, groups, index.importedByTrack, index.importedAliasToTrack, false)
        return MergeCache(
            host, backupRevision, mergedLiveRevision, start, zone, sourceId, visibility, fingerprints,
            updatedPreLegacy, cached.visibleLegacy, result, cached.fingerprintFiles, cached.awaitingFingerprintSample,
            cached.importWarning, cached.bridgedTargets, nextIndex
        )
    }

    private fun ensureTrackIndex(cached: MergeCache): TrackIndex? {
        cached.trackIndex?.let { return it }
        val sourceId = cached.sourceId
        val hostListensByTrack = cached.host.listens.groupBy { it.trackId }
        val eventsByTrack = HashMap<String, MutableList<ListeningEvent>>()
        for (event in cached.preLegacyData.events) {
            val key = event.scopedTrackId(sourceId)
            eventsByTrack.getOrPut(key) { mutableListOf() }.add(event)
        }
        val importedBundle = try { BackupService.importedBundle() } catch (_: Exception) { return null }
        val importedByTrack = HashMap<String, MutableList<ListeningEvent>>()
        val aliasToTrack = HashMap<String, String>()
        var crossTrackAlias = false
        for (event in importedBundle.events) {
            val key = event.scopedTrackId(sourceId)
            importedByTrack.getOrPut(key) { mutableListOf() }.add(event)
            val prevIdOwner = aliasToTrack.putIfAbsent(event.id, key)
            if (prevIdOwner != null && prevIdOwner != key) crossTrackAlias = true
            for (alias in event.aliases) {
                val prevAliasOwner = aliasToTrack.putIfAbsent(alias, key)
                if (prevAliasOwner != null && prevAliasOwner != key) crossTrackAlias = true
            }
        }
        val prefix = SessionIdentity.hostPrefix(sourceId)
        for (rows in hostListensByTrack.values) {
            for (row in rows) {
                val owner = aliasToTrack[prefix + row.id]
                if (owner != null && owner != row.trackId) crossTrackAlias = true
            }
        }
        val built = TrackIndex(
            hostListensByTrack = hostListensByTrack,
            eventsByTrack = eventsByTrack,
            importedByTrack = importedByTrack,
            importedAliasToTrack = aliasToTrack,
            hasImportedCrossTrackAliases = crossTrackAlias
        )
        cached.trackIndex = built
        return built
    }

    fun diagnosticPath(): String = current.databasePath?.toString() ?: "unresolved"

    fun diagnosticCandidates(): String = databaseCandidates(PluginState.pluginPath).joinToString("; ") { path ->
        "$path (file=${Files.isRegularFile(path)}, readable=${Files.isReadable(path)})"
    }

    private fun resolveDatabasePath(pluginPath: String?): Path? =
        databaseCandidates(pluginPath).firstOrNull { Files.isRegularFile(it) }

    private fun databaseCandidates(pluginPath: String?): List<Path> {
        val os = System.getProperty("os.name", "")
        val windows = os.startsWith("Windows", ignoreCase = true)
        // SPW 1.19.2's database factory uses spw.db only on Windows; Linux uses sp.db.
        val filename = if (windows) "spw.db" else "sp.db"
        val candidates = linkedSetOf<Path>()
        if (!pluginPath.isNullOrBlank()) {
            val pluginDirectory = runCatching { Path.of(pluginPath) }.getOrNull()
            // Steam subscription caches add account, item and revision directories.
            // Check only ancestors of this plugin, rather than assuming three parents
            // or searching other installations and potentially mixing library IDs.
            generateSequence(pluginDirectory) { it.parent }
                .mapTo(candidates) { it.resolve(filename) }
        }
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        // These defaults match the host's own platform path resolver. In particular,
        // its Linux path is based on user.home, rather than XDG_DATA_HOME.
        val root = when {
            windows -> System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
                ?.resolve("Salt Player for Windows")
                ?: home?.resolve("AppData/Roaming/Salt Player for Windows")
            os.startsWith("Linux", ignoreCase = true) -> home?.resolve(".local/share/Salt Player")
            else -> null
        }
        root?.resolve(filename)?.let(candidates::add)
        return candidates.toList()
    }
}
