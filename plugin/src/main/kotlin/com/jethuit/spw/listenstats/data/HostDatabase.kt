package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import java.time.ZoneId

/** Reads the host history while keeping an in-memory append cursor for the enable session. */
object HostDatabase {
    private const val RECENT_ROW_WINDOW = 256L
    private const val ROWS_PER_BLOCK = 1024
    private const val TRACK_QUERY_CHUNK = 500
    private const val HASH_OFFSET = -3750763034362895579L
    private const val HASH_PRIME = 1099511628211L

    private val cacheLock = Any()
    private var cache: Cache? = null

    private data class FileIdentity(
        val path: Path,
        val fileKey: Any?,
        val creationTime: FileTime
    )

    private data class Cache(
        val identity: FileIdentity,
        val connection: Connection,
        var rowIdSupported: Boolean,
        var rows: LinkedHashMap<Long, ListenEntry>,
        var rowBlocks: List<RowBlock>,
        var tracks: LinkedHashMap<String, TrackMeta>,
        var dataVersion: Long,
        var stable: Boolean = false,
        var digest: String? = null,
        var builtZone: ZoneId? = null,
        var builtAggregate: Boolean? = null,
        var builtData: StatsData? = null
    )

    private data class RowBatch(
        val rows: LinkedHashMap<Long, ListenEntry>,
        val blocks: List<RowBlock>
    )

    private data class RowBlock(val lastRowId: Long, val rowCount: Int, val hash: Long)

    private class RowHasher {
        private var hash = HASH_OFFSET
        private var rowCount = 0
        private var lastRowId = 0L

        fun add(rowId: Long, id: String?, trackId: String?, start: Long, duration: Long): RowBlock? {
            addLong(rowId)
            addText(id)
            addText(trackId)
            addLong(start)
            addLong(duration)
            lastRowId = rowId
            rowCount++
            return if (rowCount == ROWS_PER_BLOCK) finish() else null
        }

        fun finish(): RowBlock? {
            if (rowCount == 0) return null
            return RowBlock(lastRowId, rowCount, hash).also {
                rowCount = 0
                hash = HASH_OFFSET
            }
        }

        private fun addLong(value: Long) {
            for (shift in 0 until Long.SIZE_BITS step Byte.SIZE_BITS) {
                hash = (hash xor ((value ushr shift) and 0xff)) * HASH_PRIME
            }
        }

        private fun addText(value: String?) {
            addLong(value?.length?.toLong() ?: -1)
            value?.forEach { char ->
                hash = (hash xor (char.code and 0xff).toLong()) * HASH_PRIME
                hash = (hash xor (char.code ushr Byte.SIZE_BITS).toLong()) * HASH_PRIME
            }
        }
    }

    data class CacheMetrics(
        val validRows: Int,
        val rowDigestBlocks: Int,
        val trackRows: Int,
        val builtData: Boolean
    )

    /** Read-only diagnostics for synthetic memory analysis; does not expose cache contents. */
    fun cacheMetrics(): CacheMetrics? = synchronized(cacheLock) {
        cache?.let { CacheMetrics(it.rows.size, it.rowBlocks.size, it.tracks.size, it.builtData != null) }
    }

    /** Only a completed database read can identify a reusable snapshot across plugin restarts. */
    internal fun snapshotDigest(path: Path, data: StatsData): String? = synchronized(cacheLock) {
        val state = cache ?: return@synchronized null
        if (!state.stable || state.builtData !== data || state.identity.path != path.toAbsolutePath().normalize()) {
            return@synchronized null
        }
        state.digest ?: digest(state).also { state.digest = it }
    }

    /** The fingerprint index reads the whole Track catalog through its own read-only connection. */
    internal class TrackCatalogReader(databasePath: Path) : AutoCloseable {
        private val identity = fileIdentity(databasePath)
        private val connection = open(identity.path)
        val identityToken: String = listOf(
            identity.path.toString(), identity.fileKey?.toString().orEmpty(), identity.creationTime.toString()
        ).joinToString("\u0000")

        data class Catalog(val tracks: Map<String, TrackMeta>, val version: Long)

        fun read(): Catalog? {
            val version = dataVersion(connection)
            val pathColumn = trackPathColumn(connection)
            val tracks = LinkedHashMap<String, TrackMeta>()
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT ${trackColumns(pathColumn)} FROM Track ORDER BY id").use { rows ->
                    while (rows.next()) {
                        val track = readTrack(rows, pathColumn) ?: continue
                        if (tracks.put(track.id, track) != null) return null
                    }
                }
            }
            return Catalog(tracks, version).takeIf { dataVersion(connection) == version }
        }

        fun stillMatches(catalog: Catalog): Boolean {
            if (!sameFile(identity, fileIdentity(identity.path))) return false
            // Listen and other tables can change while audio files are being sampled.
            return dataVersion(connection) == catalog.version || read()?.tracks == catalog.tracks
        }

        override fun close() = connection.close()
    }

    /**
     * Reads one snapshot. The first read scans the history; later reads use SQLite's
     * connection-local data version and append cursor when the table is append-only.
     */
    fun load(databasePath: Path, zone: ZoneId = ZoneId.systemDefault(), aggregate: Boolean = true): StatsData =
        PerformanceProbe.measure("HostDatabase.load") { synchronized(cacheLock) {
            if (!Files.isRegularFile(databasePath)) {
                closeLocked()
                return@synchronized StatsData.empty(
                    error = "没有找到播放器听歌数据库：$databasePath",
                    databaseFound = false
                )
            }

            return@synchronized try {
                val identity = fileIdentity(databasePath)
                val state = ensureCache(identity)
                val currentVersion = dataVersion(state.connection)
                if (currentVersion != state.dataVersion) {
                    PerformanceProbe.measure("HostDatabase.refreshChanged") {
                        refreshChanged(state, currentVersion)
                    }
                }
                if (state.builtZone == zone && state.builtAggregate == aggregate) {
                    state.builtData ?: buildData(state, zone, aggregate)
                } else {
                    buildData(state, zone, aggregate)
                }
            } catch (failure: Throwable) {
                PluginLog.error("reading listening database failed", failure)
                StatsData.empty(
                    error = failure.message ?: failure.javaClass.simpleName,
                    databaseFound = true
                )
            }
        } }

    /** Closes the session-owned read connection when the plugin is disabled. */
    fun close() = synchronized(cacheLock) {
        closeLocked()
        SqliteDriver.close()
    }

    private fun ensureCache(identity: FileIdentity): Cache {
        cache?.takeIf { sameFile(it.identity, identity) }?.let { return it }
        closeLocked()
        val connection = open(identity.path)
        return try {
            val state = Cache(
                identity = identity,
                connection = connection,
                rowIdSupported = supportsRowId(connection),
                rows = LinkedHashMap(),
                rowBlocks = emptyList(),
                tracks = LinkedHashMap(),
                dataVersion = 0
            )
            val versionBeforeRead = dataVersion(connection)
            fullReload(state)
            state.stable = dataVersion(connection) == versionBeforeRead
            state.dataVersion = versionBeforeRead
            cache = state
            state
        } catch (failure: Throwable) {
            runCatching { connection.close() }
            throw failure
        }
    }

    private fun sameFile(left: FileIdentity, right: FileIdentity): Boolean {
        if (left.path != right.path) return false
        if (left.fileKey != null && right.fileKey != null) return left.fileKey == right.fileKey
        // Windows normally supplies fileKey. On a filesystem without one, creation
        // time catches replacement while avoiding invalidation on normal appends.
        return left.creationTime == right.creationTime
    }

    private fun fileIdentity(path: Path): FileIdentity {
        val normalized = path.toAbsolutePath().normalize()
        val attributes = Files.readAttributes(normalized, BasicFileAttributes::class.java)
        return FileIdentity(
            path = normalized,
            fileKey = attributes.fileKey(),
            creationTime = attributes.creationTime()
        )
    }

    private fun refreshChanged(state: Cache, versionBeforeRead: Long) {
        state.stable = false
        try {
            if (!state.rowIdSupported || !refreshTail(state)) fullReload(state)
        } catch (failure: SQLException) {
            // A concurrent schema replacement can remove rowid between prefix and tail reads.
            if (!state.rowIdSupported || supportsRowId(state.connection)) throw failure
            state.rowIdSupported = false
            fullReload(state)
        }
        state.stable = dataVersion(state.connection) == versionBeforeRead
        state.dataVersion = versionBeforeRead
    }

    private fun refreshTail(state: Cache): Boolean {
        val maxRowId = state.rowBlocks.lastOrNull()?.lastRowId ?: return false
        val floor = maxRowId.coerceAtLeast(Long.MIN_VALUE + RECENT_ROW_WINDOW) - RECENT_ROW_WINDOW
        // Keep complete blocks only. Rebuilding the last partial block in the tail means
        // an incrementally read digest uses the same boundaries as a fresh full scan.
        val prefix = state.rowBlocks.takeWhile { it.rowCount == ROWS_PER_BLOCK && it.lastRowId <= floor }
        val through = prefix.lastOrNull()?.lastRowId ?: return false
        if (!olderRowsMatch(state, prefix, through)) return false

        val tail = readRows(state.connection, rowIdSupported = true, afterRowId = through)
        val blocks = prefix + tail.blocks
        val trackIds = state.rows.asSequence()
            .filter { (rowId, _) -> rowId <= through }.map { (_, row) -> row.trackId }.toMutableSet()
        tail.rows.values.mapTo(trackIds) { it.trackId }
        val tracks = readTracks(state.connection, trackIds)
        if (blocks != state.rowBlocks || tracks != state.tracks) {
            state.rows.keys.removeIf { it > through }
            state.rows.putAll(tail.rows)
            state.rowBlocks = blocks
            state.tracks = tracks
            invalidateBuiltData(state)
        }
        return true
    }

    private fun fullReload(state: Cache) {
        val batch = try {
            readRows(state.connection, rowIdSupported = state.rowIdSupported, afterRowId = null)
        } catch (failure: SQLException) {
            // A schema replacement can remove rowid. Fall back to a row-order snapshot;
            // subsequent changes will use full reloads until the table is replaced again.
            if (!state.rowIdSupported || supportsRowId(state.connection)) throw failure
            state.rowIdSupported = false
            readRows(state.connection, rowIdSupported = false, afterRowId = null)
        }
        val tracks = readTracks(state.connection, batch.rows.values.asSequence().map { it.trackId }.toSet())
        state.rows = batch.rows
        state.rowBlocks = batch.blocks
        state.tracks = tracks
        invalidateBuiltData(state)
    }

    private fun buildData(state: Cache, zone: ZoneId, aggregate: Boolean): StatsData =
        PerformanceProbe.measure("HostDatabase.buildData") {
            buildDataInternal(state, zone, aggregate)
        }

    private fun buildDataInternal(state: Cache, zone: ZoneId, aggregate: Boolean): StatsData {
        val listens = state.rows.values
            .sortedBy { it.startTimeMs }
        val trackIds = listens.asSequence().map { it.trackId }.toSet()
        val tracks = LinkedHashMap<String, TrackMeta>()
        trackIds.forEach { id -> state.tracks[id]?.let { tracks[id] = it } }
        val daily = HashMap<LocalDate, Long>()
        val hourly = HashMap<LocalDate, LongArray>()
        val playCounts = HashMap<String, Int>()
        if (aggregate) {
            listens.forEach { entry ->
                tracks[entry.trackId]?.let { meta ->
                    if (meta.durationMs > 0 && entry.durationMs >= meta.durationMs / 2.0) {
                        playCounts[entry.trackId] = (playCounts[entry.trackId] ?: 0) + 1
                    }
                }
                splitIntoHours(entry, zone, daily, hourly)
            }
        }
        return StatsData(
            listens = listens,
            tracks = tracks,
            dailyMillis = daily,
            hourlyMillis = hourly,
            playCounts = playCounts,
            covers = emptyMap(),
            loadedAt = System.currentTimeMillis(),
            databaseFound = true,
            error = null
        ).also {
            state.builtZone = zone
            state.builtAggregate = aggregate
            state.builtData = it
        }
    }

    private fun invalidateBuiltData(state: Cache) {
        state.digest = null
        state.builtZone = null
        state.builtAggregate = null
        state.builtData = null
    }

    private fun supportsRowId(connection: Connection): Boolean = try {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT rowid FROM Listen LIMIT 0").use { }
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun readRows(
        connection: Connection,
        rowIdSupported: Boolean,
        afterRowId: Long?
    ): RowBatch = PerformanceProbe.measure("HostDatabase.readRows") {
        readRowsInternal(connection, rowIdSupported, afterRowId)
    }

    private fun readRowsInternal(
        connection: Connection,
        rowIdSupported: Boolean,
        afterRowId: Long?
    ): RowBatch {
        val rows = LinkedHashMap<Long, ListenEntry>()
        val blocks = ArrayList<RowBlock>()
        val hasher = RowHasher()
        val predicate = if (afterRowId == null) "" else " WHERE rowid > ?"
        scanRows(connection, rowIdSupported, predicate, afterRowId) { rowId, id, trackId, start, duration ->
            hasher.add(rowId, id, trackId, start, duration)?.let(blocks::add)
            if (trackId != null && duration > 0) {
                rows[rowId] = ListenEntry(id ?: "$trackId-$start", trackId, start, duration)
            }
        }
        hasher.finish()?.let(blocks::add)
        return RowBatch(rows, blocks)
    }

    private inline fun scanRows(
        connection: Connection,
        rowIdSupported: Boolean,
        predicate: String,
        bound: Long?,
        row: (Long, String?, String?, Long, Long) -> Unit
    ) {
        val select = if (rowIdSupported) {
            "SELECT rowid, id, trackId, startTime, duration FROM Listen$predicate ORDER BY rowid"
        } else {
            "SELECT NULL, id, trackId, startTime, duration FROM Listen ORDER BY startTime"
        }
        connection.prepareStatement(select).use { statement ->
            bound?.let { statement.setLong(1, it) }
            statement.executeQuery().use { result ->
                var syntheticRowId = 0L
                while (result.next()) {
                    val rowId = if (rowIdSupported) result.getLong(1) else ++syntheticRowId
                    row(rowId, result.getString(2), result.getString(3), result.getLong(4), result.getLong(5))
                }
            }
        }
    }

    private fun readTracks(connection: Connection, ids: Set<String>): LinkedHashMap<String, TrackMeta> =
        PerformanceProbe.measure("HostDatabase.readTracks") { readTracksInternal(connection, ids) }

    private fun readTracksInternal(connection: Connection, ids: Set<String>): LinkedHashMap<String, TrackMeta> {
        val result = LinkedHashMap<String, TrackMeta>()
        if (ids.isEmpty()) return result
        val pathColumn = trackPathColumn(connection)
        val columns = trackColumns(pathColumn)
        ids.chunked(TRACK_QUERY_CHUNK).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            connection.prepareStatement(
                "SELECT $columns FROM Track WHERE id IN ($placeholders)"
            ).use { statement ->
                chunk.forEachIndexed { index, id -> statement.setString(index + 1, id) }
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        val track = readTrack(rows, pathColumn) ?: continue
                        result[track.id] = track
                    }
                }
            }
        }
        return result
    }

    private fun trackColumns(pathColumn: String?): String =
        "id, title, artist, album, albumArtist, duration" + pathColumn?.let { ", \"$it\"" }.orEmpty()

    private fun readTrack(rows: ResultSet, pathColumn: String?): TrackMeta? {
        val id = rows.getString("id") ?: return null
        return TrackMeta(
            id = id,
            title = rows.getString("title") ?: "未知歌曲",
            artist = rows.getString("artist").orEmpty(),
            album = rows.getString("album").orEmpty(),
            albumArtist = rows.getString("albumArtist").orEmpty(),
            durationMs = rows.getLong("duration"),
            path = pathColumn?.let { rows.getString(it) }.orEmpty()
        )
    }

    /** Older host schemas do not expose the source path, so an empty path means unknown. */
    private fun trackPathColumn(connection: Connection): String? {
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(Track)").use { rows ->
                while (rows.next()) {
                    val name = rows.getString("name") ?: continue
                    if (name.equals("path", ignoreCase = true) ||
                        name.equals("filePath", ignoreCase = true) ||
                        name.equals("file", ignoreCase = true) ||
                        name.equals("uri", ignoreCase = true) ||
                        name.equals("url", ignoreCase = true) ||
                        name.equals("location", ignoreCase = true)) return name
                }
            }
        }
        return null
    }

    /** data_version covers the entire database. Recompute the prefix hashes before reusing it. */
    private fun olderRowsMatch(state: Cache, prefix: List<RowBlock>, through: Long): Boolean {
        val hasher = RowHasher()
        var matched = 0
        scanRows(state.connection, rowIdSupported = true, " WHERE rowid <= ?", through) { rowId, id, trackId, start, duration ->
            val block = hasher.add(rowId, id, trackId, start, duration)
            if (block != null) {
                if (block != prefix.getOrNull(matched)) return false
                matched++
            }
        }
        return matched == prefix.size && hasher.finish() == null
    }

    private fun digest(state: Cache): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
            output.writeInt(1) // Host snapshot digest format.
            output.writeString(state.identity.path.toString())
            output.writeString(state.identity.fileKey?.toString().orEmpty())
            output.writeString(state.identity.creationTime.toString())
            output.writeBoolean(state.rowIdSupported)
            output.writeInt(state.rowBlocks.size)
            output.writeLong(state.rowBlocks.sumOf { it.rowCount.toLong() })
            output.writeLong(state.rowBlocks.lastOrNull()?.lastRowId ?: 0)
            state.rowBlocks.forEach { block ->
                output.writeLong(block.lastRowId)
                output.writeInt(block.rowCount)
                output.writeLong(block.hash)
            }
            output.writeInt(state.tracks.size)
            for (id in state.tracks.keys.sorted()) {
                val track = state.tracks.getValue(id)
                output.writeString(track.id)
                output.writeString(track.title)
                output.writeString(track.artist)
                output.writeString(track.album)
                output.writeString(track.albumArtist)
                output.writeLong(track.durationMs)
                output.writeString(track.path)
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest())
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun dataVersion(connection: Connection): Long {
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA data_version").use { rows ->
                check(rows.next()) { "SQLite data_version returned no row" }
                return rows.getLong(1)
            }
        }
    }

    private fun open(path: Path): Connection = SqliteDriver.openReadOnly(path)

    private fun closeLocked() {
        cache?.let { runCatching { it.connection.close() } }
        cache = null
    }

    private fun splitIntoHours(
        entry: ListenEntry,
        zone: ZoneId,
        daily: MutableMap<LocalDate, Long>,
        hourly: MutableMap<LocalDate, LongArray>
    ) {
        TimeSplitter.split(entry.startTimeMs, entry.durationMs, zone, daily, hourly)
    }
}
