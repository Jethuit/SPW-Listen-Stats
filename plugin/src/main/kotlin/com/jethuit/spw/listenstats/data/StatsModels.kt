package com.jethuit.spw.listenstats.data

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

data class TrackMeta(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val durationMs: Long,
    /** Host file path, when the host exposes it. Empty means availability is unknown. */
    val path: String = ""
)

data class ListenEntry(
    val id: String,
    val trackId: String,
    val startTimeMs: Long,
    val durationMs: Long
)

class HostHistory internal constructor(
    internal val listens: List<ListenEntry>,
    internal val tracks: Map<String, TrackMeta>
)

data class StatsData(
    val listens: List<ListenEntry>,
    val tracks: Map<String, TrackMeta>,
    val dailyMillis: Map<LocalDate, Long>,
    val hourlyMillis: Map<LocalDate, LongArray>,
    val playCounts: Map<String, Int>,
    val covers: Map<String, ByteArray>,
    val loadedAt: Long,
    val databaseFound: Boolean,
    val error: String?,
    val events: List<ListeningEvent> = emptyList(),
    val libraryAccessDenied: Boolean = false,
    val storageWarning: String? = null,
    val importedRevision: Long? = null,
    val missingHostTrackIds: Set<String> = emptySet(),
    val statisticsStart: Long = 0,
    internal val trackDurations: Map<String, Long> = emptyMap(),
    internal val bridgedTrackIds: Map<String, String> = emptyMap(),
    // Keep the original host lists by reference, including rows hidden from this view.
    internal val sourceHistory: HostHistory? = null
) {
    // Each published instance, including copies with a warning or error, has its own UI cache key.
    internal val snapshotIdentity = Any()

    fun millisOn(date: LocalDate): Long = dailyMillis[date] ?: 0L

    fun hoursOn(date: LocalDate): LongArray = hourlyMillis[date] ?: LongArray(24)

    fun playCount(trackId: String): Int = playCounts[trackId] ?: 0

    fun sortedTracks(metric: RankingMetric = RankingMetric.Count): List<TrackRank> {
        val collator = java.text.Collator.getInstance(java.util.Locale.CHINA)
        val durations = listeningMillisByTrack()
        val entries = (playCounts.keys + durations.keys).distinct()
            .mapNotNull { id ->
                if (id in missingHostTrackIds) return@mapNotNull null
                tracks[id]?.let { TrackRank(it, playCounts[id] ?: 0, durations[id] ?: 0L) }
            }
            .filter { if (metric == RankingMetric.Count) it.count > 0 else it.durationMs > 0L }
        return entries.sortedWith(
            compareByDescending<TrackRank> { if (metric == RankingMetric.Count) it.count.toLong() else it.durationMs }
                .thenComparator { left, right -> collator.compare(left.track.title, right.track.title) }
        )
    }

    fun listeningMillisByTrack(): Map<String, Long> {
        if (trackDurations.isNotEmpty()) return trackDurations
        if (events.isNotEmpty()) {
            val sourceId = DataFiles.sourceId()
            return events.groupingBy { visibleTrackId(it, sourceId) }
                .fold(0L) { total, event -> total + event.durationMs }
        }
        return listens.groupingBy { it.trackId }.fold(0L) { total, listen -> total + listen.durationMs }
    }

    internal fun visibleTrackId(event: ListeningEvent, localLibrary: String): String =
        bridgedTrackIds[event.id] ?: event.scopedTrackId(localLibrary)

    fun rankedTracks(query: String = ""): List<RankedTrack> {
        val needle = query.trim().lowercase()
        return sortedTracks().mapIndexed { index, track -> RankedTrack(index + 1, track) }
            .filter { needle.isEmpty() || it.value.track.title.lowercase().contains(needle) ||
                it.value.track.artist.lowercase().contains(needle) }
    }

    companion object {
        fun empty(error: String? = null, databaseFound: Boolean = false): StatsData = StatsData(
            listens = emptyList(),
            tracks = emptyMap(),
            dailyMillis = emptyMap(),
            hourlyMillis = emptyMap(),
            playCounts = emptyMap(),
            covers = emptyMap(),
            loadedAt = System.currentTimeMillis(),
            databaseFound = databaseFound,
            error = error
        )
    }
}

data class TrackRank(
    val track: TrackMeta,
    val count: Int,
    val durationMs: Long = 0L
)

data class RankedTrack(val position: Int, val value: TrackRank)

data class DateRange(
    val start: LocalDate,
    val endInclusive: LocalDate
) {
    val days: Int
        get() = java.time.temporal.ChronoUnit.DAYS.between(start, endInclusive).toInt() + 1

    fun dates(): List<LocalDate> {
        val result = ArrayList<LocalDate>(days)
        var cursor = start
        while (!cursor.isAfter(endInclusive)) {
            result.add(cursor)
            cursor = cursor.plusDays(1)
        }
        return result
    }
}

fun epochMillisToLocalDateTime(millis: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime =
    java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()
