package com.jethuit.spw.listenstats.data

import kotlin.math.abs

/** Identity evidence and reconciliation are independent of SQLite and the playback lock. */
internal object SessionIdentity {
    fun hostPrefix(source: String) = "host:$source:"
    fun liveKey(id: String) = "live:$id"

    private fun hostRowId(alias: String): String? =
        alias.takeIf { it.startsWith("host:") }?.split(':', limit = 3)?.getOrNull(2)

    fun rejectedHostAlias(alias: String, rejected: Set<String>): Boolean =
        alias in rejected || hostRowId(alias)?.let { row -> rejected.any { hostRowId(it) == row } } == true

    fun firstObserved(session: LiveSession) = session.recordedSpans().minOf { it.startMs }
    private fun lastObserved(session: LiveSession) = session.recordedSpans().maxOf { it.startMs + it.durationMs }
    private fun firstPosition(session: LiveSession) =
        session.firstPositionMs ?: (firstObserved(session) - session.startTimeMs).coerceAtLeast(0)

    /** A pause moves wall-clock origin estimates, but does not rewind the playback position. */
    fun continues(previous: LiveSession, next: LiveSession): Boolean {
        if (!previous.finalized || previous.trackId != next.trackId ||
            (previous.lifecycleId != null && previous.lifecycleId == next.lifecycleId)) return false
        val gap = firstObserved(next) - lastObserved(previous)
        val from = previous.lastPositionMs ?: (firstPosition(previous) + previous.durationMs)
        val to = firstPosition(next)
        return gap >= 0 && to > 250 && to >= from - 250 && to - from <= gap + 250
    }

    fun correctImportedEvents(
        events: List<ListeningEvent>, records: List<LiveSession>, changes: Map<String, LiveSession> = emptyMap()
    ): List<ListeningEvent> {
        if (events.isEmpty()) return events
        val repairs = records.asSequence().map { changes[it.id] ?: it }
            .filter { it.rejectedHostIds.isNotEmpty() }.associateBy { liveKey(it.id) }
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

    /** Estimate assignments without touching the recorder. Only the caller may commit a repair. */
    fun reconcileOrderedSessions(
        ordered: List<LiveSession>,
        prefix: String,
        hostRows: Map<String, ListenEntry>,
        byTrack: Map<String, List<ListenEntry>>,
        nextHostStart: Map<String, Long>,
        previousFor: (Int, LiveSession) -> LiveSession?
    ): Pair<MutableMap<String, LiveSession>, MutableList<LiveSession>> {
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

    fun buildLiveEvents(
        ordered: List<LiveSession>,
        repairs: Map<String, LiveSession>,
        prefix: String,
        source: String
    ): List<ListeningEvent> =
        ordered.map { repairs[it.id] ?: it }
            .groupBy { it.hostId?.takeIf { id -> id.startsWith(prefix) } ?: liveKey(it.id) }
            .values.map { pieces ->
                val events = pieces.map { it.event(source) }
                val first = events.first()
                first.copy(
                    track = events.fold(first.track) { known, piece -> ListeningEvents.mergeTrack(known, piece.track) },
                    spans = ListeningEvents.unionSpans(events.flatMap { it.spans }),
                    aliases = events.flatMap { it.aliases + it.id }.toSet() - first.id,
                    approximate = events.any { it.approximate },
                    audioFingerprint = events.mapNotNull { it.audioFingerprint }.distinct().singleOrNull()
                )
            }
}
