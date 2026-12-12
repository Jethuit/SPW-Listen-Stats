package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.HexFormat

/** Local reporting boundary. Source records and portable backups on disk remain intact. */
internal object StatisticsStart {
    private const val KEY = "statistics_start"
    private var lastRead: Pair<Path, Boundary?>? = null
    private fun file() = DataFiles.directory().resolve("statistics-start.txt")

    private fun legacyBytes(): ByteArray? = try {
        Files.readAllBytes(file())
    } catch (_: NoSuchFileException) { null }

    sealed interface Boundary {
        data class Valid(val time: Long) : Boundary {
            init { require(time > 0) }
        }
        data class Damaged(val digest: String) : Boundary
    }

    @Synchronized fun inspect(): Boundary? {
        val directory = DataFiles.directory()
        val stored = try {
            LocalStatsDb.readMeta(directory, KEY)
        } catch (failure: IOException) {
            // During a storage outage, keep the last known cutoff for in-memory exports.
            val previous = lastRead
            if (previous == null || previous.first != directory) throw failure
            return previous.second
        }
        val boundary = if (stored == null) migrateLegacy(directory) else decode(stored.toByteArray())
        lastRead = directory to boundary
        return boundary
    }

    private fun migrateLegacy(directory: Path): Boundary? {
        val bytes = legacyBytes() ?: return null
        val boundary = decode(bytes)
        if (boundary is Boundary.Valid) {
            runCatching {
                LocalStatsDb.saveMeta(directory, KEY, boundary.time.toString())
                removeLegacy(bytes)
            }.onFailure { PluginLog.error("retained legacy statistics boundary", it) }
        }
        return boundary
    }

    private fun removeLegacy(expected: ByteArray) {
        val current = legacyBytes() ?: return
        check(current.contentEquals(expected)) { "统计起点已变化，请重试" }
        Files.delete(file())
    }

    private fun decode(bytes: ByteArray): Boundary {
        val time = bytes.toString(Charsets.UTF_8).trim().toLongOrNull()
        if (time != null && time > 0) return Boundary.Valid(time)
        // Compare original bytes so distinct malformed UTF-8 inputs remain distinguishable.
        return Boundary.Damaged(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
    }

    fun read(): Long = when (val boundary = inspect()) {
        null -> 0L
        is Boundary.Valid -> boundary.time
        is Boundary.Damaged -> error("统计起点已损坏，可在插件配置中选择“恢复全部统计”")
    }

    @Synchronized fun save(time: Long) {
        require(time > 0)
        val old = legacyBytes()
        val directory = DataFiles.directory()
        LocalStatsDb.saveMeta(directory, KEY, time.toString())
        lastRead = directory to Boundary.Valid(time)
        if (old != null) runCatching { removeLegacy(old) }
            .onFailure { PluginLog.error("retained previous statistics boundary", it) }
    }

    @Synchronized fun clear(expected: Boundary) {
        check(inspect() == expected) { "统计起点已变化，请重新选择恢复" }
        legacyBytes()?.let { bytes ->
            check(decode(bytes) == expected) { "旧统计起点与当前起点不一致，请检查旧文件" }
            removeLegacy(bytes)
        }
        val directory = DataFiles.directory()
        LocalStatsDb.saveMeta(directory, KEY, null)
        lastRead = directory to null
    }
}

internal fun ListeningEvent.since(start: Long): ListeningEvent? {
    if (start == 0L || spans.all { it.startMs >= start }) return this
    fun clip(span: ListeningSpan): ListeningSpan? {
        if (span.startMs >= start) return span
        val remaining = span.durationMs - (start - span.startMs)
        return if (remaining > 0) ListeningSpan(start, remaining) else null
    }
    val remaining = spans.mapNotNull(::clip)
    if (remaining.isEmpty()) return null
    return copy(spans = remaining, preciseSpans = preciseSpans?.mapNotNull(::clip))
}

internal fun LegacyTotals.since(start: Long): LegacyTotals {
    if (start == 0L) return this
    // Old play counts have no timestamps. Only whole, unambiguously later hours qualify.
    val boundary = Instant.ofEpochMilli(start)
    val zone = ZoneId.systemDefault()
    val day = boundary.atZone(zone).toLocalDate()
    val later = hours.filterKeys { it > day }.toMutableMap()
    hours[day]?.let { values ->
        val kept = values.copyOf()
        for (hour in kept.indices) {
            if (day.atTime(hour, 0).atZone(zone).toInstant() < boundary) kept[hour] = 0
        }
        if (kept.any { it > 0 }) later[day] = kept
    }
    return LegacyTotals(hours = later)
}
