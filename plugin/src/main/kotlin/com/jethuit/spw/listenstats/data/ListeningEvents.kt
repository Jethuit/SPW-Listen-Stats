package com.jethuit.spw.listenstats.data

import java.time.LocalDate
import java.time.ZoneId

/** Wall-clock intervals actually observed while playing; pauses never fill the gaps. */
data class ListeningSpan(val startMs: Long, val durationMs: Long)

/** Early recorders preserved elapsed time across backwards wall-clock jumps. */
internal fun repairClockOverlaps(spans: MutableList<ListeningSpan>): Boolean {
    var repaired = false
    for (index in 1 until spans.size) {
        val previous = spans[index - 1]
        val end = previous.startMs + previous.durationMs
        if (spans[index].startMs < end) {
            spans[index] = spans[index].copy(startMs = end)
            repaired = true
        }
    }
    return repaired
}

data class ListeningEvent(
    val id: String,
    val track: TrackMeta,
    val spans: List<ListeningSpan>,
    val aliases: Set<String> = emptySet(),
    val approximate: Boolean = false,
    val libraryId: String = DataFiles.sourceId(),
    // Observed evidence is retained separately from the estimated remainder in spans.
    val preciseSpans: List<ListeningSpan>? = null,
    val audioFingerprint: String? = null
) {
    val durationMs: Long get() = spans.sumOf { it.durationMs }
    fun observedSpans(): List<ListeningSpan> = preciseSpans ?: if (approximate) emptyList() else spans
    internal fun scopedTrackId(localLibrary: String): String =
        if (libraryId == localLibrary) track.id else "$libraryId:${track.id}"
}

object ListeningEvents {
    /** A larger listening snapshot must not erase already known track metadata. */
    fun mergeTrack(preferred: TrackMeta, fallback: TrackMeta): TrackMeta {
        require(preferred.id == fallback.id)
        if (preferred == fallback) return preferred
        return preferred.copy(
            title = preferred.title.takeIf { it.isNotBlank() && it != "未知歌曲" }
                ?: fallback.title.takeIf { it.isNotBlank() } ?: preferred.title,
            artist = preferred.artist.ifBlank { fallback.artist },
            album = preferred.album.ifBlank { fallback.album },
            albumArtist = preferred.albumArtist.ifBlank { fallback.albumArtist },
            durationMs = preferred.durationMs.takeIf { it > 0 } ?: fallback.durationMs,
            path = preferred.path.ifBlank { fallback.path }
        )
    }

    fun unionSpans(input: List<ListeningSpan>): List<ListeningSpan> {
        val result = mutableListOf<ListeningSpan>()
        input.filter { it.durationMs > 0 }.sortedBy { it.startMs }.forEach { span ->
            val last = result.lastOrNull()
            if (last != null && span.startMs <= last.startMs + last.durationMs) {
                result[result.lastIndex] = last.copy(durationMs =
                    maxOf(last.startMs + last.durationMs, span.startMs + span.durationMs) - last.startMs)
            } else result.add(span)
        }
        return result
    }

    /** Keep observed locations; distribute only the missing total into uncovered host intervals. */
    private fun withApproximateRemainder(snapshot: ListeningEvent, precise: List<ListeningSpan>): List<ListeningSpan> {
        if (precise.isEmpty()) return snapshot.spans
        val gaps = mutableListOf<ListeningSpan>()
        var index = 0
        for (span in unionSpans(snapshot.spans)) {
            var start = span.startMs
            val end = start + span.durationMs
            while (index < precise.size && precise[index].startMs + precise[index].durationMs <= start) index++
            var cursor = index
            while (cursor < precise.size && precise[cursor].startMs < end) {
                val observed = precise[cursor++]
                if (observed.startMs > start) gaps += ListeningSpan(start, observed.startMs - start)
                start = maxOf(start, observed.startMs + observed.durationMs)
            }
            if (start < end) gaps += ListeningSpan(start, end - start)
        }
        var remaining = snapshot.durationMs - precise.sumOf { it.durationMs }
        var capacity = gaps.sumOf { it.durationMs }
        val estimates = gaps.mapNotNull { gap ->
            // Use a shrinking budget so rounding cannot change the total or exceed a gap.
            val duration = if (capacity == gap.durationMs) remaining else
                (remaining.toDouble() * (gap.durationMs.toDouble() / capacity)).toLong()
                    .coerceIn(0L, minOf(remaining, gap.durationMs))
            capacity -= gap.durationMs
            remaining -= duration
            gap.copy(durationMs = duration).takeIf { duration > 0 }
        }
        check(remaining == 0L) { "Approximate listening remainder exceeds its snapshot" }
        return unionSpans(precise + estimates)
    }

    /** Exact branches of one confirmed play form a union; approximate snapshots remain alternatives. */
    fun union(events: List<ListeningEvent>): List<ListeningEvent> =
        PerformanceProbe.measure("ListeningEvents.union") { unionInternal(events) }

    private fun unionInternal(events: List<ListeningEvent>): List<ListeningEvent> {
        val groups = LinkedHashMap<String, ListeningEvent>()
        val owners = HashMap<String, String>()
        val localLibrary = DataFiles.sourceId()
        PerformanceProbe.measure("ListeningEvents.unionCore") { for (event in events) {
            // Most host/backup rows are independent, single-span plays. They need
            // no candidate lists, metadata reduction or interval union. Check aliases
            // too: an indirect owner must still take the full reconciliation path.
            if (event.preciseSpans == null && event.spans.size == 1 && event.spans[0].durationMs > 0 &&
                event.id !in owners && event.aliases.none { it in owners }) {
                val independent = if (event.id in event.aliases) event.copy(aliases = event.aliases - event.id) else event
                groups[independent.id] = independent
                owners[independent.id] = independent.id
                independent.aliases.forEach { owners[it] = independent.id }
                PerformanceProbe.mark("ListeningEvents.independent")
                continue
            }
            val keys = event.aliases + event.id
            val matches = keys.mapNotNull { owners[it] }.distinct()
            val candidates = matches.mapNotNull { groups.remove(it) } + event
            val chosen = candidates.maxWithOrNull(
                compareBy<ListeningEvent> { it.durationMs }.thenBy { !it.approximate }.thenBy { it.id }
            )!!
            val allKeys = candidates.flatMap { it.aliases + it.id }.toSet()
            // A verified local host alias can reconnect a backup made before identity repair.
            val identity = candidates.firstOrNull {
                it.libraryId == localLibrary && (it.id.startsWith(SessionIdentity.hostPrefix(localLibrary)) ||
                    it.aliases.any { alias -> alias.startsWith(SessionIdentity.hostPrefix(localLibrary)) })
            } ?: chosen
            val metadata = candidates.filter { it.libraryId == identity.libraryId && it.track.id == identity.track.id }.map { it.track }
                .reduce(::mergeTrack)
            val fingerprint = candidates.asSequence().filter {
                it.libraryId == identity.libraryId && it.track.id == identity.track.id
            }.mapNotNull { it.audioFingerprint }.distinct().singleOrNull()
            val precise = unionSpans(candidates.flatMap { it.observedSpans() })
            val usePrecise = precise.sumOf { it.durationMs } >= chosen.durationMs
            val merged = chosen.copy(track = metadata, libraryId = identity.libraryId,
                aliases = allKeys - chosen.id,
                spans = if (usePrecise) precise else withApproximateRemainder(chosen, precise),
                approximate = if (usePrecise) false else chosen.approximate,
                preciseSpans = if (usePrecise || precise.isEmpty()) null else precise,
                audioFingerprint = fingerprint)
            groups[merged.id] = merged
            allKeys.forEach { owners[it] = merged.id }
        } }
        return groups.values.toList()
    }

    fun aggregate(base: StatsData, input: List<ListeningEvent>, zone: ZoneId = ZoneId.systemDefault()): StatsData =
        aggregate(base, input, zone, null)

    internal fun aggregate(
        base: StatsData, input: List<ListeningEvent>, zone: ZoneId, bridge: TrackIdentityBridge?,
        eventsOnly: Boolean = false
    ): StatsData = PerformanceProbe.measure("ListeningEvents.aggregate") { aggregateInternal(base, input, zone, bridge, eventsOnly) }

    private fun aggregateInternal(
        base: StatsData, input: List<ListeningEvent>, zone: ZoneId, bridge: TrackIdentityBridge?,
        eventsOnly: Boolean = false
    ): StatsData {
        val daily = linkedMapOf<LocalDate, Long>()
        val hourly = linkedMapOf<LocalDate, LongArray>()
        val tracks = linkedMapOf<String, TrackMeta>()
        val metadata = linkedMapOf<String, TrackMeta>()
        val counts = linkedMapOf<String, Int>()
        val durations = linkedMapOf<String, Long>()
        val bridgedTrackIds = linkedMapOf<String, String>()
        val bridgedTracks = linkedMapOf<String, Pair<TrackMeta, TrackMeta>>()
        val localLibrary = DataFiles.sourceId()
        // Current library / already resolved local metadata wins. Incoming backups only fill gaps.
        // Resolve before the session union so choosing a longer old snapshot cannot choose its tags.
        PerformanceProbe.measure("ListeningEvents.aggregateMetadata") { for (event in input) {
            val trackId = event.scopedTrackId(localLibrary)
            val meta = if (event.track.id == trackId) event.track else event.track.copy(id = trackId)
            metadata[trackId] = (metadata[trackId] ?: base.tracks[trackId])?.let { mergeTrack(it, meta) } ?: meta
        } }
        val events = PerformanceProbe.measure("ListeningEvents.aggregateResolve") { union(input).mapNotNull { original ->
            val event = original.since(base.statisticsStart) ?: return@mapNotNull null
            val trackId = event.scopedTrackId(localLibrary)
            val meta = if (event.track.id == trackId) event.track else event.track.copy(id = trackId)
            val resolved = metadata[trackId]?.let { mergeTrack(it, meta) } ?: meta
            val eventTrack = if (resolved.id == event.track.id) resolved else resolved.copy(id = event.track.id)
            val current = bridge?.resolve(event.libraryId, event.track, event.audioFingerprint)
            if (current != null) {
                bridgedTrackIds[event.id] = current.id
                val fallback = resolved.copy(id = current.id)
                val existing = bridgedTracks[current.id]?.second
                bridgedTracks[current.id] = current to (existing?.let { mergeTrack(it, fallback) } ?: fallback)
                event // The original metadata and timing evidence remain available to backup/export.
            } else {
                if (bridge != null && !bridge.isVisible(event.track)) return@mapNotNull null
                tracks[trackId] = resolved
                if (event.track == eventTrack) event else event.copy(track = eventTrack)
            }
        } }
        if (eventsOnly) return base.copy(events = events)
        for ((id, pair) in bridgedTracks) {
            val (current, historical) = pair
            val preferred = tracks[id]?.let { mergeTrack(current, it) } ?: current
            tracks[id] = mergeTrack(preferred, historical)
        }
        PerformanceProbe.measure("ListeningEvents.aggregateTimeSplit") { for (event in events) {
            val historicalId = event.scopedTrackId(localLibrary)
            val trackId = bridgedTrackIds[event.id] ?: historicalId
            event.spans.forEach { TimeSplitter.split(it.startMs, it.durationMs, zone, daily, hourly) }
            val eventDuration = event.durationMs
            if (eventDuration > 0L) {
                durations[trackId] = (durations[trackId] ?: 0L) + eventDuration
            }
            val songDuration = metadata[historicalId]?.durationMs?.takeIf { it > 0L } ?: event.track.durationMs
            if (songDuration > 0 && eventDuration >= songDuration / 2.0) {
                counts[trackId] = (counts[trackId] ?: 0) + 1
            }
        } }
        return base.copy(listens = if (base.statisticsStart == 0L) base.listens else emptyList(),
            events = events, dailyMillis = daily, hourlyMillis = hourly,
            tracks = tracks, playCounts = counts, loadedAt = System.currentTimeMillis(),
            trackDurations = durations, bridgedTrackIds = bridgedTrackIds,
            missingHostTrackIds = base.missingHostTrackIds - bridgedTracks.keys)
    }
}
