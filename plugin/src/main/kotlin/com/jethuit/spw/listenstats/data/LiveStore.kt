package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import kotlinx.serialization.json.*
import androidx.compose.runtime.mutableStateListOf
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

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
    var path: String = ""
) {
    fun copyForStore(): LiveSession = copy(spans = spans.toMutableList(), hostAliases = hostAliases.toSet(), rejectedHostIds = rejectedHostIds.toSet())
    fun copyForDisplay(): LiveSession = copyForStore()
    fun recordedSpans(): List<ListeningSpan> =
        if (spans.isEmpty() && durationMs > 0) listOf(ListeningSpan(startTimeMs, durationMs)) else spans.toList()
    fun trackMeta() = TrackMeta(trackId, title, artist, album, albumArtist, trackDurationMs, path)
    fun event(libraryId: String = DataFiles.sourceId()) = ListeningEvent("live:$id",
        trackMeta(),
        recordedSpans(),
        aliases = hostAliases + setOfNotNull(hostId), approximate = approximate, libraryId = libraryId)
}

object LiveStore {
    private const val MAX_TRACKED_REVISIONS = 256

    // Entries are replaced, never mutated after publication. toList() retains an ordered,
    // structurally shared snapshot in O(1), including for concurrent merges.
    private val sessions = mutableStateListOf<LiveSession>()
    private val indices = HashMap<String, Int>()
    private val sessionsByTrack = HashMap<String, MutableList<String>>()
    private val pendingDirtyIds = LinkedHashSet<String>()
    private var loadedDirectory: Path? = null

    // Tracks which trackIds changed at each revision so StatsStore can incrementally
    // re-merge only the playing song instead of re-aggregating the entire history.
    private val recentChanges = LinkedHashMap<Long, Set<String>>()
    private var minTrackedRevision = 0L

    @Synchronized private fun records(): List<LiveSession> = sessions.toList()
    private var writable = true
    @Volatile private var error: String? = null
    private val writer = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "ListenStats-Storage").apply { isDaemon = true } })
    private var pendingSave: Future<*>? = null
    private var replaceableSave = false
    /** Changes whenever the live input or its durable storage status changes. */
    private val mutationRevision = AtomicLong()
    @Synchronized fun storageError(): String? = error
    @Synchronized fun revision(): Long = mutationRevision.get()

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
        val ids = sessionsByTrack[trackId] ?: return emptyList()
        return ids.mapNotNull { id -> indices[id]?.let { sessions[it] } }
    }

    @Synchronized
    internal fun hasAnyRejectedHostIds(): Boolean =
        sessions.any { it.rejectedHostIds.isNotEmpty() }

    @Synchronized fun load() {
        pendingSave?.get()
        pendingSave = null
        recordRevisionLocked(null)
        indices.clear()
        sessions.clear()
        sessionsByTrack.clear()
        pendingDirtyIds.clear()
        writable = true
        error = null
        val directory = DataFiles.directory().toAbsolutePath().normalize()
        if (loadedDirectory != null && loadedDirectory != directory) {
            LocalStatsDb.close()
        }
        loadedDirectory = directory
        val legacyFile = directory.resolve("live-sessions.json")
        val dbFile = LocalStatsDb.databasePath(directory)
        val hasDb = Files.isRegularFile(dbFile)
        val hasLegacy = Files.isRegularFile(legacyFile)
        if (!hasDb && !hasLegacy) return

        try {
            if (hasLegacy && (!hasDb || !LocalStatsDb.isLiveJsonMigrated(directory))) {
                val migrated = parseLegacyLiveJson(legacyFile)
                val source = DataFiles.sourceId(directory)
                LocalStatsDb.migrateLiveJson(directory, source, migrated)
                PluginLog.info("migrated ${migrated.size} live sessions from live-sessions.json to listen-stats.db")
            }
            val loaded = LocalStatsDb.loadLiveSessions(directory)
            sessions.addAll(loaded.sessions)
            sessions.forEachIndexed { index, record ->
                indices[record.id] = index
                sessionsByTrack.getOrPut(record.trackId) { mutableListOf() }.add(record.id)
            }
            pendingDirtyIds.addAll(loaded.repairedIds)
        } catch (failure: Exception) {
            // Never replace unreadable historical data with an empty database.
            writable = false
            error = "实时记录文件无法读取，已保留原文件；新记录暂时仅在内存中"
            PluginLog.error("live sessions unreadable; preserving original file", failure)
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
            // Repair intervals produced by older versions during wall-clock corrections.
            // Preserve elapsed duration and recorded order; only the wall placement is approximate.
            var repaired = false
            for (index in 1 until spans.size) {
                val previous = spans[index - 1]
                val end = previous.startMs + previous.durationMs
                if (spans[index].startMs < end) {
                    spans[index] = spans[index].copy(startMs = end)
                    repaired = true
                }
            }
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

    /** Wait for any pending storage write and close the local SQLite database handle. */
    fun close() {
        val pending = synchronized(this) {
            pendingSave.also { pendingSave = null }
        }
        runCatching { pending?.get() }
        LocalStatsDb.close()
    }

    @Synchronized private fun enqueueSave(replaceable: Boolean): Future<*>? {
        if (!writable) return null
        val directory = DataFiles.directory().toAbsolutePath().normalize()
        if (loadedDirectory == null) loadedDirectory = directory
        // A newer save supersedes an unstarted queued task. Pending dirty IDs stay accumulated
        // in pendingDirtyIds and are drained atomically when the task actually executes.
        val previous = pendingSave
        if (replaceableSave && previous is Runnable && writer.remove(previous)) previous.cancel(false)
        replaceableSave = replaceable
        return writer.submit { writeDirty(directory) }.also { pendingSave = it }
    }

    private fun writeDirty(directory: Path) {
        val (entries, hadError) = synchronized(this) {
            if (!writable) return
            val snapshot = pendingDirtyIds.mapNotNull { id ->
                indices[id]?.let { seq -> seq to sessions[seq] }
            }
            pendingDirtyIds.clear()
            snapshot to (error != null)
        }
        if (entries.isEmpty() && !hadError) return
        val previousError = error
        try {
            val source = DataFiles.sourceId(directory)
            LocalStatsDb.upsertLiveSessions(directory, source, entries)
            synchronized(this) {
                error = null
                if (error != previousError) recordRevisionLocked(emptySet())
            }
        } catch (failure: Exception) {
            synchronized(this) {
                if (loadedDirectory == directory) {
                    entries.forEach { (_, session) -> pendingDirtyIds.add(session.id) }
                }
                error = "实时记录保存失败：${failure.message}"
                if (error != previousError) recordRevisionLocked(emptySet())
            }
            PluginLog.error("saving live sessions failed", failure)
        }
    }

    @Synchronized fun upsert(session: LiveSession) {
        val index = indices[session.id]
        val previous = index?.let { sessions[it] }
        val oldHostId = previous?.hostId
        val oldAliases = previous?.hostAliases.orEmpty()
        val rejected = previous?.rejectedHostIds.orEmpty() + session.rejectedHostIds
        val updated = session.copyForStore().also {
            // The accumulator may still hold a pre-migration copy of this session.
            if (oldHostId != null) {
                it.hostId = oldHostId
                session.hostId?.takeIf { alias -> alias != oldHostId }?.let { alias -> it.hostAliases += alias }
            }
            it.hostAliases += oldAliases
            it.rejectedHostIds = rejected
            it.hostAliases = it.hostAliases.filterNot { alias -> rejectedHostAlias(alias, rejected) }.toSet()
            if (it.hostId?.let { alias -> rejectedHostAlias(alias, rejected) } == true) it.hostId = null
        }
        if (previous == updated) return
        if (index == null) {
            indices[updated.id] = sessions.size
            sessions.add(updated)
            sessionsByTrack.getOrPut(updated.trackId) { mutableListOf() }.add(updated.id)
        } else sessions[index] = updated
        pendingDirtyIds.add(updated.id)
        recordRevisionLocked(setOf(updated.trackId))
    }

    private fun hostRowId(alias: String): String? =
        alias.takeIf { it.startsWith("host:") }?.split(':', limit = 3)?.getOrNull(2)

    private fun rejectedHostAlias(alias: String, rejected: Set<String>): Boolean =
        alias in rejected || hostRowId(alias)?.let { row -> rejected.any { hostRowId(it) == row } } == true

    internal fun firstObserved(session: LiveSession) = session.recordedSpans().minOf { it.startMs }
    private fun lastObserved(session: LiveSession) = session.recordedSpans().maxOf { it.startMs + it.durationMs }
    private fun firstPosition(session: LiveSession) =
        session.firstPositionMs ?: (firstObserved(session) - session.startTimeMs).coerceAtLeast(0)

    /** A pause moves wall-clock origin estimates, but does not rewind the playback position. */
    private fun continues(previous: LiveSession, next: LiveSession): Boolean {
        if (!previous.finalized || previous.trackId != next.trackId ||
            (previous.lifecycleId != null && previous.lifecycleId == next.lifecycleId)) return false
        val gap = firstObserved(next) - lastObserved(previous)
        val from = previous.lastPositionMs ?: (firstPosition(previous) + previous.durationMs)
        val to = firstPosition(next)
        return gap >= 0 && to > 250 && to >= from - 250 && to - from <= gap + 250
    }

    /**
     * A session left unfinished by a crash can be resumed when the same track is
     * observed again. Graceful stops finalize sessions and are never resumed.
     */
    @Synchronized fun findOpen(trackId: String, nowMs: Long = System.currentTimeMillis()): LiveSession? {
        val cutoff = nowMs - 6 * 60 * 60 * 1000L
        return sessionsForTrack(trackId)
            .filter { !it.finalized && it.startTimeMs >= cutoff }
            .maxByOrNull { it.startTimeMs }
            ?.copyForDisplay()
    }

    /** Called only for the first valid playback observation after initialization. */
    @Synchronized fun recoverOpen(trackId: String, nowMs: Long = System.currentTimeMillis(), deferSave: Boolean = false): LiveSession? {
        val recovered = findOpen(trackId, nowMs)
        finalizeOpenExcept(recovered?.id, deferSave)
        return recovered
    }

    @Synchronized fun finalizeOpenExcept(keepId: String? = null, deferSave: Boolean = false) {
        val changedTracks = LinkedHashSet<String>()
        sessions.toList().filter { !it.finalized && it.id != keepId }.forEach {
            val finalized = it.copy(finalized = true)
            sessions[indices.getValue(it.id)] = finalized
            pendingDirtyIds.add(finalized.id)
            changedTracks.add(finalized.trackId)
        }
        if (changedTracks.isNotEmpty()) {
            recordRevisionLocked(changedTracks)
            if (deferSave) requestSave() else save()
        }
    }

    fun snapshot() = records().map { it.copyForDisplay() }
    @Synchronized fun size() = sessions.size

    /** Apply local identity repairs before stale backup aliases can join unrelated plays. */
    fun correctImportedEvents(events: List<ListeningEvent>) = correctImportedEvents(events, records())

    private fun correctImportedEvents(events: List<ListeningEvent>, records: List<LiveSession>): List<ListeningEvent> {
        val repairs = records.filter { it.rejectedHostIds.isNotEmpty() }.associateBy { "live:${it.id}" }
        if (repairs.isEmpty()) return events
        return events.map { event ->
            val keys = event.aliases + event.id
            val rejected = keys.mapNotNull { repairs[it] }.flatMap { it.rejectedHostIds }.toSet()
            if (rejected.isEmpty()) event else {
                val accepted = keys.filterNot { rejectedHostAlias(it, rejected) }.toSet()
                val id = event.id.takeIf { it in accepted } ?: accepted.first { it in repairs }
                event.copy(id = id, aliases = accepted - id)
            }
        }
    }

    internal data class TrackMatchResult(
        val liveEvents: List<ListeningEvent>,
        val repairedRecords: List<LiveSession>
    )

    /**
     * Reconcile live sessions for a single track against that track's host rows, using the
     * exact same matching and durable identity-repair rules as full [merge].
     */
    internal fun matchAndBuildTrackLiveEvents(
        trackId: String,
        hostListensForTrack: List<ListenEntry>,
        source: String,
        trackVisible: (TrackMeta) -> Boolean
    ): TrackMatchResult {
        val trackRecords = sessionsForTrack(trackId)
        val orderedTrack = trackRecords.filter { it.durationMs > 0 && trackVisible(it.trackMeta()) }
            .sortedBy { firstObserved(it) }
        if (orderedTrack.isEmpty()) return TrackMatchResult(emptyList(), emptyList())

        val prefix = "host:$source:"
        val sortedHost = hostListensForTrack.sortedBy { it.startTimeMs }
        val hostRows = sortedHost.associateBy { it.id }
        val nextHostStart = sortedHost.zipWithNext().associate { (a, b) -> a.id to b.startTimeMs }

        // Only when multiple sessions for this track coexist with host rows does the global
        // immediate predecessor matter for `continues(previous, session)`.
        val previousBySessionId: Map<String, LiveSession?> = if (orderedTrack.size > 1 && sortedHost.isNotEmpty()) {
            computeImmediatePredecessors(orderedTrack, trackVisible)
        } else emptyMap()

        val (repairs, changedInputs) = reconcileOrderedSessions(
            ordered = orderedTrack,
            prefix = prefix,
            hostRows = hostRows,
            byTrack = mapOf(trackId to sortedHost),
            nextHostStart = nextHostStart,
            previousFor = { index, session ->
                if (orderedTrack.size > 1 && sortedHost.isNotEmpty()) previousBySessionId[session.id]
                else orderedTrack.getOrNull(index - 1)
            }
        )
        publishRepairs(repairs, changedInputs)
        val liveEvents = buildLiveEvents(orderedTrack, repairs, prefix, source)
        val updatedTrackRecords = if (repairs.isEmpty()) trackRecords else trackRecords.map { repairs[it.id] ?: it }
        return TrackMatchResult(liveEvents, updatedTrackRecords)
    }

    private fun computeImmediatePredecessors(
        orderedTrack: List<LiveSession>,
        trackVisible: (TrackMeta) -> Boolean
    ): Map<String, LiveSession?> {
        val allVisible = records().filter { it.durationMs > 0 && trackVisible(it.trackMeta()) }
            .sortedBy { firstObserved(it) }
        val targetIds = orderedTrack.map { it.id }.toHashSet()
        val result = HashMap<String, LiveSession?>(orderedTrack.size)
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
    ): StatsData = PerformanceProbe.measure("LiveStore.merge") {
        mergeInternal(host, importedEvents, trackVisible)
    }

    private fun mergeInternal(
        host: StatsData,
        importedEvents: List<ListeningEvent>,
        trackVisible: (TrackMeta) -> Boolean
    ): StatsData {
        val source = DataFiles.sourceId()
        val visibleIds = host.tracks.filterValues(trackVisible).keys
        val missingTrackIds = mutableSetOf<String>()
        val visibleHost = host.copy(
            listens = host.listens.filter { it.trackId !in host.tracks || it.trackId in visibleIds },
            tracks = host.tracks.filterKeys { it in visibleIds }
        )
        val prefix = "host:$source:"
        val original = records()
        val ordered = original.filter { it.durationMs > 0 && trackVisible(it.trackMeta()) }
            .sortedBy { firstObserved(it) }
        val hostEvents = PerformanceProbe.measure("LiveStore.buildHostEvents") {
            visibleHost.listens.map { listen ->
                val track = visibleHost.tracks[listen.trackId] ?: run {
                    missingTrackIds.add(listen.trackId)
                    TrackMeta(listen.trackId, "未知歌曲", "", "", "", 0)
                }
                ListeningEvent("host:$source:${listen.id}", track,
                    listOf(ListeningSpan(listen.startTimeMs, listen.durationMs)),
                    approximate = true, libraryId = source)
            }
        }
        val hostRows = PerformanceProbe.measure("LiveStore.indexHostRows") {
            if (ordered.isEmpty()) emptyMap() else visibleHost.listens.associateBy { it.id }
        }
        val byTrack = PerformanceProbe.measure("LiveStore.groupHostByTrack") {
            if (ordered.isEmpty()) emptyMap() else
                visibleHost.listens.groupBy { it.trackId }.mapValues { (_, rows) -> rows.sortedBy { it.startTimeMs } }
        }
        val nextHostStart = PerformanceProbe.measure("LiveStore.buildNextHostStart") {
            byTrack.values.flatMap { rows ->
                rows.zipWithNext().map { (a, b) -> a.id to b.startTimeMs }
            }.toMap()
        }
        val (repairs, changedInputs) = PerformanceProbe.measure("LiveStore.matchCandidates") {
            reconcileOrderedSessions(
                ordered = ordered,
                prefix = prefix,
                hostRows = hostRows,
                byTrack = byTrack,
                nextHostStart = nextHostStart,
                previousFor = { index, _ -> ordered.getOrNull(index - 1) }
            )
        }
        publishRepairs(repairs, changedInputs)
        val liveEvents = PerformanceProbe.measure("LiveStore.buildLiveEvents") {
            buildLiveEvents(ordered, repairs, prefix, source)
        }
        return ListeningEvents.aggregate(visibleHost.copy(missingHostTrackIds = missingTrackIds), hostEvents + liveEvents +
            correctImportedEvents(importedEvents, if (repairs.isEmpty()) original else original.map { repairs[it.id] ?: it }).filter { trackVisible(it.track) })
    }

    private fun reconcileOrderedSessions(
        ordered: List<LiveSession>,
        prefix: String,
        hostRows: Map<String, ListenEntry>,
        byTrack: Map<String, List<ListenEntry>>,
        nextHostStart: Map<String, Long>,
        previousFor: (Int, LiveSession) -> LiveSession?
    ): Pair<Map<String, LiveSession>, List<LiveSession>> {
        val assigned = mutableMapOf<String, MutableList<LiveSession>>()
        val repairs = mutableMapOf<String, LiveSession>()
        val changedInputs = mutableListOf<LiveSession>()
        ordered.forEachIndexed { index, session ->
            val observed = session.recordedSpans()
            val first = firstObserved(session)
            val previous = previousFor(index, session)
            val candidate = byTrack[session.trackId].orEmpty().filter { listen ->
                if (listen.trackId != session.trackId || listen.startTimeMs > first + 250) return@filter false
                val members = assigned["$prefix${listen.id}"].orEmpty()
                val disjoint = members.all { other ->
                    other.recordedSpans().none { a -> observed.any { b ->
                        a.startMs < b.startMs + b.durationMs && b.startMs < a.startMs + a.durationMs
                    } }
                }
                val continuation = previous != null && previous in members && continues(previous, session)
                val sameOrigin = members.isNotEmpty() && members.all { other ->
                    (session.lifecycleId == null || session.lifecycleId != other.lifecycleId) &&
                        abs(other.startTimeMs - session.startTimeMs) <= 250
                }
                // A recent completed host row cannot own a new observation occurring after
                // its recorded interval. Empty assignments are not proof of a shared play.
                val origin = session.observedOriginMs ?: session.startTimeMs
                val root = members.isEmpty() && abs(listen.startTimeMs - origin) <= 10_000 &&
                    (first < listen.startTimeMs + listen.durationMs ||
                        abs(listen.startTimeMs - origin) <= 250)
                val laterPlay = nextHostStart[listen.id]?.let { next ->
                    next > listen.startTimeMs && next <= first && next <= origin + 250
                } == true
                disjoint && !laterPlay && (root || sameOrigin || continuation)
            }.minByOrNull { abs(it.startTimeMs - session.startTimeMs) }
            val oldId = session.hostId
            val newId = candidate?.let { "$prefix${it.id}" }
                ?: oldId?.takeUnless { old -> old.startsWith(prefix) && old.removePrefix(prefix) in hostRows }
            val resolved = if (oldId != newId) session.copy().also { updated ->
                if (oldId != null && hostRowId(oldId) != newId?.let { hostRowId(it) }) {
                    updated.rejectedHostIds += updated.hostAliases.filter { hostRowId(it) == hostRowId(oldId) } + oldId
                    updated.hostAliases = updated.hostAliases.filterNot {
                        rejectedHostAlias(it, updated.rejectedHostIds)
                    }.toSet()
                } else if (oldId != null) updated.hostAliases += oldId // source identity migration
                updated.hostId = newId
                // A row with newly confirmed evidence is no longer rejected.
                if (newId != null) updated.rejectedHostIds = updated.rejectedHostIds.filterNot {
                    hostRowId(it) == hostRowId(newId)
                }.toSet()
                repairs[updated.id] = updated
                changedInputs.add(session)
            } else session
            resolved.hostId?.takeIf { it.startsWith(prefix) }?.let {
                assigned.getOrPut(it) { mutableListOf() }.add(session)
            }
        }
        return repairs to changedInputs
    }

    private fun publishRepairs(repairs: Map<String, LiveSession>, changedInputs: List<LiveSession>) {
        if (repairs.isEmpty()) return
        // Publish only repairs whose input still has the same identity. Playback or a new
        // enable session may have replaced a record while the host matching ran.
        val write = synchronized(this) {
            val appliedTracks = LinkedHashSet<String>()
            for (record in changedInputs) {
                val updated = repairs.getValue(record.id)
                val index = indices[record.id] ?: continue
                if (sessions[index] === record) {
                    sessions[index] = updated
                    pendingDirtyIds.add(updated.id)
                    appliedTracks.add(updated.trackId)
                }
            }
            if (appliedTracks.isNotEmpty()) {
                recordRevisionLocked(appliedTracks)
                enqueueSave(replaceable = false)
            } else null
        }
        // A completed identity repair is durable before returning it to backup callers.
        write?.get()
    }

    private fun buildLiveEvents(
        ordered: List<LiveSession>,
        repairs: Map<String, LiveSession>,
        prefix: String,
        source: String
    ): List<ListeningEvent> =
        ordered.map { repairs[it.id] ?: it }
            .groupBy { it.hostId?.takeIf { id -> id.startsWith(prefix) } ?: "live:${it.id}" }
            .values.map { pieces ->
                val events = pieces.map { it.event(source) }
                val first = events.first()
                first.copy(
                    track = events.fold(first.track) { known, piece -> ListeningEvents.mergeTrack(known, piece.track) },
                    spans = ListeningEvents.unionSpans(events.flatMap { it.spans }),
                    aliases = events.flatMap { it.aliases + it.id }.toSet() - first.id,
                    approximate = events.any { it.approximate }
                )
            }
}
