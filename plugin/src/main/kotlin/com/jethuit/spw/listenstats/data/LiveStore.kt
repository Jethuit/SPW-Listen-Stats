package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.data.LocalStatsDb.LiveRow
import com.jethuit.spw.listenstats.data.LocalStatsDb.LiveRows
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.util.concurrent.CancellationException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class LiveSession(
    val id: String,
    val trackId: String,
    val startTimeMs: Long,
    var durationMs: Long,
    var title: String,
    var artist: String,
    var album: String,
    var albumArtist: String,
    var trackDurationMs: Long,
    var finalized: Boolean,
    val spans: MutableList<ListeningSpan> = mutableListOf(),
    var approximate: Boolean = false,
    var hostId: String? = null,
    var hostAliases: Set<String> = emptySet(),
    val firstPositionMs: Long? = null,
    var lastPositionMs: Long? = null,
    val lifecycleId: String? = null,
    var rejectedHostIds: Set<String> = emptySet(),
    val observedOriginMs: Long? = null,
    var path: String = "",
    val audioFingerprint: String? = null
) {
    fun copyForStore(): LiveSession = copy(spans = spans.toMutableList(), hostAliases = hostAliases.toSet(), rejectedHostIds = rejectedHostIds.toSet())
    fun copyForDisplay(): LiveSession = copyForStore()
    fun recordedSpans(): List<ListeningSpan> =
        if (spans.isEmpty() && durationMs > 0) listOf(ListeningSpan(startTimeMs, durationMs)) else spans.toList()
    fun trackMeta() = TrackMeta(trackId, title, artist, album, albumArtist, trackDurationMs, path)
    fun event(libraryId: String = DataFiles.sourceId()) = ListeningEvent(SessionIdentity.liveKey(id),
        trackMeta(),
        recordedSpans(),
        aliases = hostAliases + setOfNotNull(hostId), approximate = approximate, libraryId = libraryId,
        audioFingerprint = audioFingerprint)
}

object LiveStore {
    private const val MAX_TRACKED_REVISIONS = 256

    // The startup path reads only a sequence bound. Retain rows accessed or modified in
    // this enable session, and hydrate the whole history only if a full merge needs it.
    // Published sessions are replaced, never mutated.
    private val storageOrder = compareBy<LiveRow> { it.seq }.thenBy { it.rowId }
    private val sessions = LinkedHashMap<String, LiveRow>()
    private val sessionsByTrack = HashMap<String, MutableSet<String>>()
    private val openIds = LinkedHashSet<String>()
    private val rejectedIds = LinkedHashSet<String>()
    private val unreadableIds = HashSet<String>()
    private val loadedTracks = HashSet<String>()
    private var allLoaded = false
    private var openLoaded = false
    private var rejectedLoaded = false
    private var nextSequence = 0
    private var initialSequence = 0
    private val pendingDirtyIds = LinkedHashSet<String>()
    private var writeInProgress = false
    private var loadedDirectory: Path? = null
    private var openedRevision = 0L
    private var rollupReady = false

    // Tracks which trackIds changed at each revision so StatsStore can incrementally
    // re-merge only the playing song instead of re-aggregating the entire history.
    private val recentChanges = LinkedHashMap<Long, Set<String>>()
    private var minTrackedRevision = 0L

    @Synchronized private fun records(): List<LiveSession> {
        if (!allLoaded) {
            readRowsLocked(LiveRows.All)
            val ordered = sessions.values.sortedWith(storageOrder)
            sessions.clear()
            ordered.forEach { sessions[it.session.id] = it }
            allLoaded = true
            loadedTracks.clear()
        }
        return sessions.values.map { it.session }
    }
    private var writable = true
    @Volatile private var error: String? = null
    private val writer = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "ListenStats-Storage").apply { isDaemon = true } })
    private var pendingSave: Future<*>? = null
    private var replaceableSave = false
    /** Changes whenever the live input or its durable storage status changes. */
    private val mutationRevision = AtomicLong()
    @Synchronized fun storageError(): String? = error ?: if (unreadableIds.isEmpty()) null
        else "已跳过 ${unreadableIds.size} 条损坏的实时记录，原记录已保留"
    @Synchronized internal fun exportWarning(): String? {
        if (!allLoaded) records()
        return if (!writable || unreadableIds.isNotEmpty()) storageError() else null
    }

    @Synchronized fun revision(): Long = mutationRevision.get()

    @Synchronized internal fun canUseRollup(revision: Long): Boolean =
        rollupReady && writable && error == null && !writeInProgress && pendingDirtyIds.isEmpty() &&
            revision == mutationRevision.get() && loadedDirectory == dataDirectory()

    private fun recordRevisionLocked(changedTracks: Set<String>?) {
        val rev = mutationRevision.incrementAndGet()
        if (changedTracks == null) {
            recentChanges.clear()
            minTrackedRevision = rev
            return
        }
        recentChanges[rev] = changedTracks
        while (recentChanges.size > MAX_TRACKED_REVISIONS) {
            val oldest = recentChanges.entries.iterator().next()
            minTrackedRevision = oldest.key
            recentChanges.remove(oldest.key)
        }
    }

    /**
     * Returns the set of track IDs modified strictly after [fromRevision], or null when a
     * full reload / large change burst occurred and the caller should perform a full merge.
     */
    @Synchronized
    internal fun changedTracksSince(fromRevision: Long): Set<String>? {
        val current = mutationRevision.get()
        if (fromRevision == current) return emptySet()
        if (fromRevision < minTrackedRevision || fromRevision > current) return null
        val affected = LinkedHashSet<String>()
        for (rev in (fromRevision + 1)..current) {
            val tracks = recentChanges[rev] ?: return null
            affected.addAll(tracks)
        }
        return affected
    }

    @Synchronized
    internal fun sessionsForTrack(trackId: String): List<LiveSession> {
        if (!allLoaded && loadedTracks.add(trackId)) readRowsLocked(LiveRows.ByTrack, trackId)
        val ids = sessionsByTrack[trackId] ?: return emptyList()
        return ids.map { sessions.getValue(it) }.sortedWith(storageOrder).map { it.session }
    }

    @Synchronized
    internal fun hasAnyRejectedHostIds(): Boolean {
        loadRejectedLocked()
        return rejectedIds.isNotEmpty()
    }

    fun load() = drainPending { loadLocked() }

    /** Resolve the indexed unfinished rows before unload can cut off the first recovery read. */
    internal fun loadForPlayback() = drainPending {
        loadLocked()
        loadOpenLocked()
    }

    private fun loadLocked() {
        recordRevisionLocked(null)
        openedRevision = mutationRevision.get()
        sessions.clear()
        sessionsByTrack.clear()
        openIds.clear()
        rejectedIds.clear()
        unreadableIds.clear()
        loadedTracks.clear()
        allLoaded = false
        openLoaded = false
        rejectedLoaded = false
        nextSequence = 0
        initialSequence = 0
        pendingDirtyIds.clear()
        rollupReady = false
        writable = true
        error = null
        val directory = dataDirectory()
        if (loadedDirectory != null && loadedDirectory != directory) {
            LocalStatsDb.close()
        }
        loadedDirectory = directory
        val legacyFile = directory.resolve("live-sessions.json")
        val dbFile = LocalStatsDb.databasePath(directory)
        val hasDb = Files.isRegularFile(dbFile)
        val hasLegacy = Files.isRegularFile(legacyFile)
        try {
            if (hasLegacy && (!hasDb || !LocalStatsDb.isLiveJsonMigrated(directory))) {
                val migrated = parseLegacyLiveJson(legacyFile)
                val source = DataFiles.sourceId(directory)
                LocalStatsDb.migrateLiveJson(directory, source, migrated)
                PluginLog.info("migrated ${migrated.size} live sessions from live-sessions.json to listen-stats.db")
            }
            if (hasDb || hasLegacy) nextSequence = LocalStatsDb.nextLiveSequence(directory)
            initialSequence = nextSequence
            rollupReady = true
        } catch (failure: Exception) {
            readFailedLocked(failure)
        }
    }

    private fun dataDirectory(): Path = DataFiles.directory().toAbsolutePath().normalize()

    private fun readRowsLocked(selection: LiveRows, value: String? = null) {
        val directory = loadedDirectory ?: return
        if (!writable || !Files.isRegularFile(LocalStatsDb.databasePath(directory))) return
        try {
            for (row in LocalStatsDb.readLiveSessions(directory, selection, value, ::skipInvalidRowLocked)) {
                if (row.session.id in sessions) continue
                publishLocked(row)
                if (row.repaired) pendingDirtyIds.add(row.session.id)
            }
        } catch (failure: Exception) {
            readFailedLocked(failure)
        }
    }

    private fun skipInvalidRowLocked(id: String, seq: Int) {
        if (!unreadableIds.add(id)) return
        sessions.remove(id)?.let { sessionsByTrack[it.session.trackId]?.remove(id) }
        pendingDirtyIds.remove(id)
        openIds.remove(id)
        rejectedIds.remove(id)
        rollupReady = false
        recordRevisionLocked(null)
        PluginLog.error("skipping invalid live session at seq=$seq; original row preserved")
    }

    private fun readFailedLocked(failure: Exception) {
        // Never overwrite unreadable history. Already observed sessions remain available.
        writable = false
        error = "实时记录文件无法读取，已保留原文件；新记录暂时仅在内存中"
        recordRevisionLocked(null)
        PluginLog.error("live sessions unreadable; preserving original file", failure)
    }

    private fun publishLocked(row: LiveRow) {
        val session = row.session
        val previous = sessions.put(session.id, row)?.session
        if (previous != null && previous.trackId != session.trackId) {
            sessionsByTrack[previous.trackId]?.remove(session.id)
        }
        sessionsByTrack.getOrPut(session.trackId) { LinkedHashSet() }.add(session.id)
        if (session.finalized) openIds.remove(session.id) else openIds.add(session.id)
        if (session.rejectedHostIds.isEmpty()) rejectedIds.remove(session.id) else rejectedIds.add(session.id)
    }

    private fun loadOpenLocked() {
        if (!allLoaded && !openLoaded) {
            readRowsLocked(LiveRows.Open)
            openLoaded = true
        }
    }

    private fun loadRejectedLocked() {
        if (!allLoaded && !rejectedLoaded) {
            readRowsLocked(LiveRows.Rejected)
            rejectedLoaded = true
        }
    }

    private fun parseLegacyLiveJson(file: Path): List<LiveSession> {
        val root = Json.parseToJsonElement(Files.readString(file)).jsonObject
        val version = root["version"]!!.jsonPrimitive.int
        require(version in 1..2) { "unsupported live session version" }
        val loaded = LinkedHashMap<String, LiveSession>()
        root["sessions"]!!.jsonArray.forEach { element ->
            val item = element.jsonObject
            fun str(key: String) = item[key]?.jsonPrimitive?.contentOrNull.orEmpty()
            fun num(key: String) = item[key]?.jsonPrimitive?.long ?: 0L
            val spans = item["spans"]?.jsonArray?.map {
                val pair = it.jsonArray
                ListeningSpan(pair[0].jsonPrimitive.long, pair[1].jsonPrimitive.long)
            }?.toMutableList() ?: mutableListOf()
            require(num("duration") >= 0 && spans.all { it.durationMs > 0 })
            if (version == 2) require(spans.sumOf { it.durationMs } == num("duration"))
            if (version == 1 && num("duration") > 0) spans.add(ListeningSpan(num("startTime"), num("duration")))
            val repaired = repairClockOverlaps(spans)
            val finalized = if (version == 1) true
                else item["finalized"]?.jsonPrimitive?.booleanOrNull ?: true
            loaded[str("id")] = LiveSession(str("id"), str("trackId"), num("startTime"), num("duration"),
                str("title"), str("artist"), str("album"), str("albumArtist"), num("trackDuration"),
                finalized, spans, repaired || version == 1 || item["approximate"]?.jsonPrimitive?.booleanOrNull == true,
                item["hostId"]?.jsonPrimitive?.contentOrNull,
                item["hostAliases"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet(),
                item["firstPosition"]?.jsonPrimitive?.longOrNull,
                item["lastPosition"]?.jsonPrimitive?.longOrNull,
                item["lifecycleId"]?.jsonPrimitive?.contentOrNull,
                item["rejectedHostIds"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet(),
                item["observedOrigin"]?.jsonPrimitive?.longOrNull,
                item["path"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
        return loaded.values.toList()
    }

    fun save() {
        enqueueSave(replaceable = false)?.get()
    }

    fun requestSave() {
        enqueueSave(replaceable = true)
    }

    /** Called after playback and session jobs stop producing updates. Failed writes requeue their rows. */
    @Synchronized internal fun needsFinalSave(): Boolean = writable && pendingDirtyIds.isNotEmpty()

    /** Wait for any pending storage write and close the local SQLite database handle. */
    fun close() = drainPending {
        rollupReady = false
        recordRevisionLocked(null)
        openedRevision = mutationRevision.get()
        LocalStatsDb.close()
    }

    private fun drainPending(action: () -> Unit) {
        while (true) {
            val pending = synchronized(this) {
                val previous = pendingSave
                if (previous == null || previous.isDone) {
                    pendingSave = null
                    action()
                    return
                }
                previous
            }
            try {
                pending.get()
            } catch (_: CancellationException) {
                // A more recent queued write replaced the one we were awaiting.
            }
        }
    }

    @Synchronized private fun enqueueSave(replaceable: Boolean): Future<*>? {
        if (!writable) return null
        val directory = loadedDirectory ?: dataDirectory().also { loadedDirectory = it }
        // A newer save supersedes an unstarted queued task. Pending dirty IDs stay accumulated
        // in pendingDirtyIds and are drained atomically when the task actually executes.
        val previous = pendingSave
        if (replaceableSave && previous is Runnable && writer.remove(previous)) previous.cancel(false)
        replaceableSave = replaceable
        return writer.submit { writeDirty(directory) }.also { pendingSave = it }
    }

    private fun writeDirty(directory: Path) {
        val (entries, previousError) = synchronized(this) {
            if (!writable) return
            if (pendingDirtyIds.isEmpty() && error == null) return
            val snapshot = pendingDirtyIds.map { id ->
                val row = sessions.getValue(id)
                row.seq to row.session
            }
            pendingDirtyIds.clear()
            writeInProgress = true
            snapshot to error
        }
        try {
            val source = DataFiles.sourceId(directory)
            LocalStatsDb.upsertLiveSessions(directory, source, entries)
            synchronized(this) {
                if (writable) {
                    error = null
                    if (previousError != null) recordRevisionLocked(emptySet())
                }
            }
        } catch (failure: Exception) {
            synchronized(this) {
                entries.forEach { (_, session) -> pendingDirtyIds.add(session.id) }
                if (writable) {
                    error = "实时记录保存失败：${failure.message}"
                    if (error != previousError) recordRevisionLocked(emptySet())
                }
            }
            PluginLog.error("saving live sessions failed", failure)
        } finally {
            synchronized(this) { writeInProgress = false }
        }
    }

    fun upsert(session: LiveSession) = upsert(session, null)

    @Synchronized internal fun upsert(session: LiveSession, fingerprints: TrackFingerprintIndex.Snapshot?) {
        if (!allLoaded && session.id !in sessions) readRowsLocked(LiveRows.ById, session.id)
        if (session.id in unreadableIds) return
        val row = sessions[session.id]
        val previous = row?.session
        val oldHostId = previous?.hostId
        val oldAliases = previous?.hostAliases.orEmpty()
        val rejected = previous?.rejectedHostIds.orEmpty() + session.rejectedHostIds
        val fingerprint = previous?.audioFingerprint ?: session.audioFingerprint ?: fingerprints?.fingerprint(session.trackMeta())
        val stored = if (fingerprint == session.audioFingerprint) session else session.copy(audioFingerprint = fingerprint)
        val updated = stored.copyForStore().also {
            // The accumulator may still hold a pre-migration copy of this session.
            if (oldHostId != null) {
                it.hostId = oldHostId
                session.hostId?.takeIf { alias -> alias != oldHostId }?.let { alias -> it.hostAliases += alias }
            }
            it.hostAliases += oldAliases
            it.rejectedHostIds = rejected
            it.hostAliases = it.hostAliases.filterNot { alias -> SessionIdentity.rejectedHostAlias(alias, rejected) }.toSet()
            if (it.hostId?.let { alias -> SessionIdentity.rejectedHostAlias(alias, rejected) } == true) it.hostId = null
        }
        if (previous == updated) return
        val replacement = if (row == null) {
            LiveRow(nextSequence, updated).also { nextSequence = Math.incrementExact(nextSequence) }
        } else {
            row.copy(session = updated)
        }
        publishLocked(replacement)
        pendingDirtyIds.add(updated.id)
        recordRevisionLocked(setOfNotNull(updated.trackId, previous?.trackId))
    }

    /**
     * A session left unfinished by a crash can be resumed when the same track is
     * observed again. Graceful stops finalize sessions and are never resumed.
     */
    @Synchronized fun findOpen(trackId: String, nowMs: Long = System.currentTimeMillis()): LiveSession? {
        loadOpenLocked()
        val cutoff = nowMs - 6 * 60 * 60 * 1000L
        return openIds.asSequence().map { sessions.getValue(it) }
            .filter { it.session.trackId == trackId && it.session.startTimeMs >= cutoff }
            .maxWithOrNull(compareBy<LiveRow> { it.session.startTimeMs }.then(storageOrder.reversed()))
            ?.session
            ?.copyForDisplay()
    }

    /** Called only for the first valid playback observation after initialization. */
    fun recoverOpen(trackId: String, nowMs: Long = System.currentTimeMillis(), deferSave: Boolean = false): LiveSession? {
        val (recovered, save) = synchronized(this) {
            val open = findOpen(trackId, nowMs)
            open to finalizeOpenLocked(open?.id, deferSave)
        }
        if (!deferSave) save?.get()
        return recovered
    }

    fun finalizeOpenExcept(keepId: String? = null, deferSave: Boolean = false) {
        val save = synchronized(this) { finalizeOpenLocked(keepId, deferSave) }
        if (!deferSave) save?.get()
    }

    private fun finalizeOpenLocked(keepId: String?, deferSave: Boolean): Future<*>? {
        loadOpenLocked()
        val changedTracks = LinkedHashSet<String>()
        for (id in openIds.toList()) {
            if (id == keepId) continue
            val row = sessions.getValue(id)
            val finalized = row.session.copy(finalized = true)
            publishLocked(row.copy(session = finalized))
            pendingDirtyIds.add(finalized.id)
            changedTracks.add(finalized.trackId)
        }
        if (changedTracks.isEmpty()) return null
        recordRevisionLocked(changedTracks)
        return enqueueSave(replaceable = deferSave)
    }

    fun snapshot() = records().map { it.copyForDisplay() }
    @Synchronized fun size(): Int {
        if (allLoaded || !writable || initialSequence == 0) return sessions.size
        val directory = loadedDirectory ?: return sessions.size
        if (!Files.isRegularFile(LocalStatsDb.databasePath(directory))) return sessions.size
        return try {
            LocalStatsDb.countLiveSessionsBefore(directory, initialSequence) +
                sessions.values.count { it.seq >= initialSequence }
        } catch (failure: Exception) {
            readFailedLocked(failure)
            sessions.size
        }
    }

    /** Apply local identity repairs before stale backup aliases can join unrelated plays. */
    fun correctImportedEvents(events: List<ListeningEvent>): List<ListeningEvent> {
        if (events.isEmpty()) return events
        val records = synchronized(this) {
            loadRejectedLocked()
            rejectedIds.map { sessions.getValue(it).session }
        }
        return SessionIdentity.correctImportedEvents(events, records)
    }

    private fun computeImmediatePredecessors(
        orderedTrack: List<LiveSession>,
        trackVisible: (TrackMeta) -> Boolean
    ): Map<String, LiveSession?> {
        // Only a preceding piece of the same track can continue an older playback.
        // Distinct plays (including those that restart at zero) need no global scan.
        val targetIds = orderedTrack.zipWithNext().mapNotNullTo(HashSet()) { (previous, next) ->
            next.id.takeIf { SessionIdentity.continues(previous, next) }
        }
        if (targetIds.isEmpty()) return emptyMap()
        val allVisible = records().filter { it.durationMs > 0 && trackVisible(it.trackMeta()) }
            .sortedBy { SessionIdentity.firstObserved(it) }
        val result = HashMap<String, LiveSession?>(targetIds.size)
        for (index in allVisible.indices) {
            val item = allVisible[index]
            if (item.id in targetIds) {
                result[item.id] = allVisible.getOrNull(index - 1)
            }
        }
        return result
    }

    fun merge(
        host: StatsData,
        importedEvents: List<ListeningEvent> = emptyList(),
        trackVisible: (TrackMeta) -> Boolean = TrackVisibility.Snapshot()::isVisible
    ): StatsData = mergeWithRevision(host, importedEvents, trackVisible, revision()).data

    /** Reconcile all readable sources without publishing view-dependent repairs or changing storage. */
    internal fun eventsForBackup(data: StatsData, imported: List<ListeningEvent>, start: Long): List<ListeningEvent> {
        val history = data.sourceHistory
        val host = StatsData.empty().copy(
            listens = history?.listens ?: data.listens,
            tracks = history?.tracks ?: data.tracks,
            statisticsStart = start
        )
        val extra = if (history == null) data.events + imported else imported
        return mergeWithRevision(host, extra, { true }, revision(), forBackup = true).data.events
    }

    internal data class MergeResult(val data: StatsData, val liveRevision: Long)

    internal fun mergeWithRevision(
        host: StatsData,
        importedEvents: List<ListeningEvent>,
        trackVisible: (TrackMeta) -> Boolean,
        liveRevision: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        bridge: TrackIdentityBridge? = null,
        fingerprints: TrackFingerprintIndex.Snapshot? = null,
        forBackup: Boolean = false,
        trackScope: String? = null
    ): MergeResult = PerformanceProbe.measure("LiveStore.merge") {
        val source = DataFiles.sourceId()
        val missingTrackIds = mutableSetOf<String>()
        val visibleHost = if (forBackup) host else {
            val tracks = host.tracks.filterValues(trackVisible)
            host.copy(
                sourceHistory = HostHistory(host.listens, host.tracks),
                listens = host.listens.filter { it.trackId !in host.tracks || it.trackId in tracks },
                tracks = tracks
            )
        }
        val prefix = SessionIdentity.hostPrefix(source)
        val original = if (trackScope == null) records() else sessionsForTrack(trackScope)
        val ordered = original.filter { it.durationMs > 0 && trackVisible(it.trackMeta()) }
            .sortedBy { SessionIdentity.firstObserved(it) }
        val recovered = if (bridge == null) emptyList() else original.filter { record ->
            if (record.durationMs <= 0) return@filter false
            val track = record.trackMeta()
            !trackVisible(track) && bridge.resolve(source, track, record.audioFingerprint) != null
        }.sortedBy(SessionIdentity::firstObserved)
        val hostEvents = PerformanceProbe.measure("LiveStore.buildHostEvents") {
            visibleHost.listens.map { listen ->
                val track = visibleHost.tracks[listen.trackId] ?: run {
                    missingTrackIds.add(listen.trackId)
                    TrackMeta(listen.trackId, "未知歌曲", "", "", "", 0)
                }
                ListeningEvent(prefix + listen.id, track,
                    listOf(ListeningSpan(listen.startTimeMs, listen.durationMs)),
                    approximate = true, libraryId = source)
            }
        }
        val hostRows = PerformanceProbe.measure("LiveStore.indexHostRows") {
            if (ordered.isEmpty() && recovered.isEmpty()) emptyMap() else visibleHost.listens.associateBy { it.id }
        }
        val byTrack = PerformanceProbe.measure("LiveStore.groupHostByTrack") {
            if (ordered.isEmpty() && recovered.isEmpty()) emptyMap() else
                visibleHost.listens.groupBy { it.trackId }.mapValues { (_, rows) -> rows.sortedBy { it.startTimeMs } }
        }
        val nextHostStart = PerformanceProbe.measure("LiveStore.buildNextHostStart") {
            byTrack.values.flatMap { rows ->
                rows.zipWithNext().map { (a, b) -> a.id to b.startTimeMs }
            }.toMap()
        }
        val predecessors = if (trackScope != null && ordered.size > 1 && hostRows.isNotEmpty()) {
            computeImmediatePredecessors(ordered, trackVisible)
        } else null
        val (repairs, changedInputs) = PerformanceProbe.measure("LiveStore.matchCandidates") {
            SessionIdentity.reconcileOrderedSessions(
                ordered = ordered,
                prefix = prefix,
                hostRows = hostRows,
                byTrack = byTrack,
                nextHostStart = nextHostStart,
                previousFor = { index, session ->
                    if (predecessors == null) ordered.getOrNull(index - 1) else predecessors[session.id]
                }
            )
        }
        recordFingerprints(original, repairs, changedInputs, fingerprints)
        val matchedRevision = if (forBackup) liveRevision else publishRepairs(repairs, changedInputs, liveRevision)
        val liveEvents = PerformanceProbe.measure("LiveStore.buildLiveEvents") {
            SessionIdentity.buildLiveEvents(ordered, repairs, prefix, source)
        }
        val recoveredEvents = if (recovered.isEmpty()) emptyList() else {
            // Reconcile retained history against the original host rows for this view only.
            val (matched) = SessionIdentity.reconcileOrderedSessions(recovered, prefix, hostRows, byTrack, nextHostStart) { index, _ ->
                recovered.getOrNull(index - 1)
            }
            SessionIdentity.buildLiveEvents(recovered, matched, prefix, source)
        }
        val corrected = SessionIdentity.correctImportedEvents(importedEvents, original, repairs).filter {
            trackVisible(it.track) || bridge?.resolve(it.libraryId, it.track, it.audioFingerprint) != null
        }
        val data = ListeningEvents.aggregate(visibleHost.copy(missingHostTrackIds = missingTrackIds),
            buildList(hostEvents.size + liveEvents.size + recoveredEvents.size + corrected.size) {
                addAll(hostEvents)
                addAll(liveEvents)
                addAll(recoveredEvents)
                addAll(corrected)
            }, zone, bridge, eventsOnly = forBackup)
        MergeResult(data, matchedRevision)
    }

    private fun recordFingerprints(
        records: List<LiveSession>,
        repairs: MutableMap<String, LiveSession>,
        changedInputs: MutableList<LiveSession>,
        fingerprints: TrackFingerprintIndex.Snapshot?
    ) {
        if (fingerprints == null) return
        val known = HashMap<TrackMeta, String?>()
        for (original in records) {
            val record = repairs[original.id] ?: original
            if (record.audioFingerprint != null) continue
            val track = record.trackMeta()
            if (track.path.isBlank()) continue
            val digest = if (track in known) known[track] else fingerprints.fingerprint(track).also { known[track] = it }
            if (digest == null) continue
            if (record === original) changedInputs.add(original)
            repairs[record.id] = record.copy(audioFingerprint = digest)
        }
    }

    private fun publishRepairs(
        repairs: Map<String, LiveSession>,
        changedInputs: List<LiveSession>,
        liveRevision: Long
    ): Long {
        if (repairs.isEmpty()) return liveRevision
        // Publish only repairs whose input still has the same identity. Playback or a new
        // enable session may have replaced a record while the host matching ran.
        val (write, matchedRevision) = synchronized(this) {
            if (liveRevision < openedRevision) return liveRevision
            val appliedTracks = LinkedHashSet<String>()
            for (record in changedInputs) {
                val updated = repairs.getValue(record.id)
                val row = sessions[record.id] ?: continue
                if (row.session === record) {
                    publishLocked(row.copy(session = updated))
                    pendingDirtyIds.add(updated.id)
                    appliedTracks.add(updated.trackId)
                }
            }
            if (appliedTracks.isEmpty()) return liveRevision
            // The current merge already reflects its own repairs. An intervening sample,
            // storage-status change, or another merge's repair must still invalidate it.
            val previousRevision = mutationRevision.get()
            recordRevisionLocked(appliedTracks)
            val coveredRevision = if (previousRevision == liveRevision) mutationRevision.get() else liveRevision
            enqueueSave(replaceable = false) to coveredRevision
        }
        // A completed identity repair is durable before returning it to backup callers.
        write?.get()
        return matchedRevision
    }
}
