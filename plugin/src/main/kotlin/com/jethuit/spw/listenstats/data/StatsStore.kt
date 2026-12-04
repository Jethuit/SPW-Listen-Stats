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
        val eventsByTrack: HashMap<String, List<ListeningEvent>>,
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
        val bridgedTargets: Set<String> = preLegacyData.bridgedTrackIds.values.toSet(),
        var trackIndex: TrackIndex? = null
    )

    fun initialize(pluginPath: String?) {
        val databasePath = resolveDatabasePath(pluginPath)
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
                visibility, fingerprints, preLegacy, legacy, checkedFiles, awaitingSample, stableEvidence)
            if (current === session && rollupKey != null && result.error == null && stableEvidence && !awaitingSample) {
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

    private fun storageWarning(): String? = LiveStore.storageError()?.let { "$it。可从更多操作导出当前统计。" }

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
        stableEvidence: Boolean = true
    ): StatsData {
        val merged = BackupCodec.applyLegacy(preLegacy, legacy)
        val result = merged.copy(storageWarning = storageWarning(), importedRevision = backupRevision)
        synchronized(session.lock) {
            session.merge = if (result.error == null && stableEvidence) {
                MergeCache(host, backupRevision, liveRevision, preLegacy.statisticsStart, zone, sourceId,
                    visibility, fingerprints, preLegacy, legacy, result, fingerprintFiles, awaitingFingerprintSample)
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
            val updated = cached.data.copy(storageWarning = storageWarning(), importedRevision = backupRevision)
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

        val daily = HashMap(prev.dailyMillis)
        val hourly = HashMap(prev.hourlyMillis)
        val clonedDays = HashSet<LocalDate>()
        val tracks = LinkedHashMap(prev.tracks)
        val playCounts = LinkedHashMap(prev.playCounts)
        val trackDurations = LinkedHashMap(prev.listeningMillisByTrack())
        val missingHostTrackIds = prev.missingHostTrackIds.toMutableSet()
        val updatedEventsByTrack = HashMap(index.eventsByTrack)
        val replacedOldEvents = HashMap<String, List<ListeningEvent>>(changedTracks.size)
        var mergedLiveRevision = liveRevision

        for (trackId in changedTracks) {
            val hostTrack = host.tracks[trackId]
            val hostTrackVisible = hostTrack == null || visibility.isVisible(hostTrack)
            val hostListensForTrack = if (hostTrackVisible) index.hostListensByTrack[trackId].orEmpty() else emptyList()

            val hostEventsForTrack = if (hostListensForTrack.isEmpty()) {
                missingHostTrackIds.remove(trackId)
                emptyList()
            } else {
                val trackMeta = hostTrack ?: run {
                    missingHostTrackIds.add(trackId)
                    TrackMeta(trackId, "未知歌曲", "", "", "", 0)
                }
                if (hostTrack != null) missingHostTrackIds.remove(trackId)
                hostListensForTrack.map { listen ->
                    ListeningEvent(
                        id = "host:$sourceId:${listen.id}",
                        track = trackMeta,
                        spans = listOf(ListeningSpan(listen.startTimeMs, listen.durationMs)),
                        approximate = true,
                        libraryId = sourceId
                    )
                }
            }

            val match = LiveStore.matchAndBuildTrackLiveEvents(
                trackId, hostListensForTrack, sourceId, visibility::isVisible, mergedLiveRevision, fingerprints
            )
            mergedLiveRevision = match.liveRevision
            val rawImportedForTrack = index.importedByTrack[trackId].orEmpty()
            // Guard against an imported event from another track referencing a live/host alias of this track.
            for (liveEvent in match.liveEvents) {
                val ownerA = index.importedAliasToTrack[liveEvent.id]
                if (ownerA != null && ownerA != trackId) return null
                for (alias in liveEvent.aliases) {
                    val owner = index.importedAliasToTrack[alias]
                    if (owner != null && owner != trackId) return null
                }
            }
            val visibleImportedForTrack = if (rawImportedForTrack.isEmpty()) emptyList()
                else LiveStore.correctImportedEvents(rawImportedForTrack).filter { visibility.isVisible(it.track) }

            val combinedInput = ArrayList<ListeningEvent>(
                hostEventsForTrack.size + match.liveEvents.size + visibleImportedForTrack.size
            )
            combinedInput.addAll(hostEventsForTrack)
            combinedInput.addAll(match.liveEvents)
            combinedInput.addAll(visibleImportedForTrack)

            var resolvedMeta: TrackMeta? = hostTrack?.takeIf { hostTrackVisible }
            for (event in combinedInput) {
                val meta = if (event.track.id == trackId) event.track else event.track.copy(id = trackId)
                resolvedMeta = resolvedMeta?.let { ListeningEvents.mergeTrack(it, meta) } ?: meta
            }

            val newTrackEvents = if (combinedInput.isEmpty()) emptyList() else {
                ListeningEvents.union(combinedInput).mapNotNull { original ->
                    val clipped = original.since(start) ?: return@mapNotNull null
                    val meta = resolvedMeta ?: clipped.track
                    val eventTrack = if (meta.id == clipped.track.id) meta else meta.copy(id = clipped.track.id)
                    if (clipped.track == eventTrack) clipped else clipped.copy(track = eventTrack)
                }
            }

            val oldTrackEvents = updatedEventsByTrack[trackId].orEmpty()
            replacedOldEvents[trackId] = oldTrackEvents

            applyTimeDelta(oldTrackEvents, newTrackEvents, zone, daily, hourly, clonedDays)

            if (newTrackEvents.isEmpty()) {
                tracks.remove(trackId)
                playCounts.remove(trackId)
                trackDurations.remove(trackId)
                updatedEventsByTrack.remove(trackId)
            } else {
                tracks[trackId] = resolvedMeta ?: newTrackEvents.first().track
                var count = 0
                var totalDuration = 0L
                for (event in newTrackEvents) {
                    val dur = event.durationMs
                    totalDuration += dur
                    if (event.track.durationMs > 0 && dur >= event.track.durationMs / 2.0) count++
                }
                if (count > 0) playCounts[trackId] = count else playCounts.remove(trackId)
                if (totalDuration > 0L) trackDurations[trackId] = totalDuration else trackDurations.remove(trackId)
                updatedEventsByTrack[trackId] = newTrackEvents
            }
        }

        val updatedEvents = rebuildFlatEvents(prev.events, changedTracks, replacedOldEvents, updatedEventsByTrack, sourceId)
        val updatedPreLegacy = prev.copy(
            events = updatedEvents,
            dailyMillis = daily,
            hourlyMillis = hourly,
            tracks = tracks,
            playCounts = playCounts,
            missingHostTrackIds = missingHostTrackIds,
            loadedAt = System.currentTimeMillis(),
            trackDurations = trackDurations
        )
        val merged = BackupCodec.applyLegacy(updatedPreLegacy, cached.visibleLegacy)
        val result = merged.copy(storageWarning = storageWarning(), importedRevision = backupRevision)
        val nextIndex = TrackIndex(
            hostListensByTrack = index.hostListensByTrack,
            eventsByTrack = updatedEventsByTrack,
            importedByTrack = index.importedByTrack,
            importedAliasToTrack = index.importedAliasToTrack,
            hasImportedCrossTrackAliases = false
        )
        return MergeCache(
            host = host,
            backupRevision = backupRevision,
            liveRevision = mergedLiveRevision,
            statisticsStart = start,
            zone = zone,
            sourceId = sourceId,
            visibility = visibility,
            fingerprints = cached.fingerprints,
            preLegacyData = updatedPreLegacy,
            visibleLegacy = cached.visibleLegacy,
            data = result,
            fingerprintFiles = cached.fingerprintFiles,
            awaitingFingerprintSample = cached.awaitingFingerprintSample,
            bridgedTargets = cached.bridgedTargets,
            trackIndex = nextIndex
        )
    }

    private fun ensureTrackIndex(cached: MergeCache): TrackIndex? {
        cached.trackIndex?.let { return it }
        val sourceId = cached.sourceId
        val hostListensByTrack = cached.host.listens.groupBy { it.trackId }
        val eventsByTrack = HashMap<String, MutableList<ListeningEvent>>()
        for (event in cached.preLegacyData.events) {
            val key = scopedTrackId(event, sourceId)
            eventsByTrack.getOrPut(key) { mutableListOf() }.add(event)
        }
        val importedBundle = try { BackupService.importedBundle() } catch (_: Exception) { return null }
        val importedByTrack = HashMap<String, MutableList<ListeningEvent>>()
        val aliasToTrack = HashMap<String, String>()
        var crossTrackAlias = false
        for (event in importedBundle.events) {
            val key = scopedTrackId(event, sourceId)
            importedByTrack.getOrPut(key) { mutableListOf() }.add(event)
            val prevIdOwner = aliasToTrack.putIfAbsent(event.id, key)
            if (prevIdOwner != null && prevIdOwner != key) crossTrackAlias = true
            for (alias in event.aliases) {
                val prevAliasOwner = aliasToTrack.putIfAbsent(alias, key)
                if (prevAliasOwner != null && prevAliasOwner != key) crossTrackAlias = true
            }
        }
        val built = TrackIndex(
            hostListensByTrack = hostListensByTrack,
            eventsByTrack = HashMap<String, List<ListeningEvent>>(eventsByTrack.size).apply {
                eventsByTrack.forEach { (k, v) -> put(k, v) }
            },
            importedByTrack = importedByTrack,
            importedAliasToTrack = aliasToTrack,
            hasImportedCrossTrackAliases = crossTrackAlias
        )
        cached.trackIndex = built
        return built
    }

    private fun scopedTrackId(event: ListeningEvent, sourceId: String): String =
        if (event.libraryId == sourceId) event.track.id else "${event.libraryId}:${event.track.id}"

    private fun applyTimeDelta(
        oldEvents: List<ListeningEvent>,
        newEvents: List<ListeningEvent>,
        zone: ZoneId,
        daily: MutableMap<LocalDate, Long>,
        hourly: MutableMap<LocalDate, LongArray>,
        clonedDays: MutableSet<LocalDate>
    ) {
        val oldDaily = HashMap<LocalDate, Long>()
        val oldHourly = HashMap<LocalDate, LongArray>()
        for (event in oldEvents) {
            for (span in event.spans) TimeSplitter.split(span.startMs, span.durationMs, zone, oldDaily, oldHourly)
        }
        val newDaily = HashMap<LocalDate, Long>()
        val newHourly = HashMap<LocalDate, LongArray>()
        for (event in newEvents) {
            for (span in event.spans) TimeSplitter.split(span.startMs, span.durationMs, zone, newDaily, newHourly)
        }
        val touchedDates = LinkedHashSet<LocalDate>(oldHourly.size + newHourly.size)
        touchedDates.addAll(oldHourly.keys)
        touchedDates.addAll(newHourly.keys)
        for (date in touchedDates) {
            val oldHours = oldHourly[date]
            val newHours = newHourly[date]
            val target = if (clonedDays.add(date)) {
                (hourly[date]?.copyOf() ?: LongArray(24)).also { hourly[date] = it }
            } else {
                hourly.getOrPut(date) { LongArray(24) }
            }
            var daySum = 0L
            for (hour in 0..23) {
                val updated = target[hour] - (oldHours?.get(hour) ?: 0L) + (newHours?.get(hour) ?: 0L)
                target[hour] = updated.coerceAtLeast(0L)
                daySum += target[hour]
            }
            if (daySum > 0L) {
                daily[date] = daySum
            } else {
                daily.remove(date)
                hourly.remove(date)
            }
        }
    }

    private fun rebuildFlatEvents(
        oldEvents: List<ListeningEvent>,
        changedTracks: Set<String>,
        replacedOldEvents: Map<String, List<ListeningEvent>>,
        updatedEventsByTrack: Map<String, List<ListeningEvent>>,
        sourceId: String
    ): List<ListeningEvent> {
        val allOldEmpty = changedTracks.all { replacedOldEvents[it].isNullOrEmpty() }
        if (allOldEmpty) {
            val addedCount = changedTracks.sumOf { updatedEventsByTrack[it]?.size ?: 0 }
            val result = ArrayList<ListeningEvent>(oldEvents.size + addedCount)
            result.addAll(oldEvents)
            for (trackId in changedTracks) {
                updatedEventsByTrack[trackId]?.let { result.addAll(it) }
            }
            return result
        }
        val removedCount = changedTracks.sumOf { replacedOldEvents[it]?.size ?: 0 }
        val addedCount = changedTracks.sumOf { updatedEventsByTrack[it]?.size ?: 0 }
        val result = ArrayList<ListeningEvent>((oldEvents.size - removedCount + addedCount).coerceAtLeast(0))
        for (event in oldEvents) {
            if (scopedTrackId(event, sourceId) !in changedTracks) result.add(event)
        }
        for (trackId in changedTracks) {
            updatedEventsByTrack[trackId]?.let { result.addAll(it) }
        }
        return result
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
