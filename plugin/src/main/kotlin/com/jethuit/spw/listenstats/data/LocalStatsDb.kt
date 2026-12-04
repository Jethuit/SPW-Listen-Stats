package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.sql.Types
import java.time.LocalDate
import java.util.UUID

/**
 * Plugin-owned SQLite WAL database (`listen-stats.db`) storing live listening sessions
 * and imported backup batches with atomic transactions and O(1) dirty-row persistence.
 */
internal object LocalStatsDb {
    const val FILE_NAME = "listen-stats.db"
    const val META_SOURCE_ID = "source_id"
    const val META_MIGRATED_LIVE_JSON = "migrated_live_json"
    const val META_MIGRATED_IMPORTED_SIG = "migrated_imported_sig"
    private const val SCHEMA_VERSION = 3
    private const val ROLLUP_EPOCH = "rollup_inputs_epoch"

    private val lock = Any()
    private var activePath: Path? = null
    private var activeConnection: Connection? = null

    fun databasePath(directory: Path = DataFiles.directory()): Path =
        directory.toAbsolutePath().normalize().resolve(FILE_NAME)

    fun close() = synchronized(lock) {
        closeLocked()
    }

    private fun closeLocked() {
        activeConnection?.let { connection ->
            runCatching { connection.close() }
                .onFailure { PluginLog.error("closing local stats db failed", it) }
        }
        activeConnection = null
        activePath = null
    }

    private fun <T> withConnection(directory: Path, action: (Connection) -> T): T = synchronized(lock) {
        val path = databasePath(directory)
        val connection = ensureOpenLocked(path)
        try {
            action(connection)
        } catch (failure: Throwable) {
            if (!connection.autoCommit) {
                runCatching { connection.rollback() }
                runCatching { connection.autoCommit = true }
            }
            // Drop cached connection on IO/SQL failures so the next attempt starts clean.
            closeLocked()
            throw failure
        }
    }

    private fun ensureOpenLocked(path: Path): Connection {
        val existing = activeConnection
        if (existing != null && activePath == path && !existing.isClosed) {
            return existing
        }
        closeLocked()
        val connection = SqliteDriver.openReadWrite(path)
        try {
            ensureSchema(connection)
            activeConnection = connection
            activePath = path
            return connection
        } catch (failure: Throwable) {
            runCatching { connection.close() }
            throw failure
        }
    }

    private fun ensureSchema(connection: Connection) {
        val currentVersion = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA user_version").use { rows ->
                if (rows.next()) rows.getInt(1) else 0
            }
        }
        if (currentVersion > SCHEMA_VERSION) {
            error("本地统计数据库版本过新 (v$currentVersion)，请更新插件")
        }
        if (currentVersion == SCHEMA_VERSION) return

        connection.autoCommit = false
        try {
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS live_sessions (
                        id TEXT PRIMARY KEY,
                        seq INTEGER NOT NULL,
                        track_id TEXT NOT NULL,
                        start_time_ms INTEGER NOT NULL,
                        duration_ms INTEGER NOT NULL,
                        title TEXT NOT NULL,
                        artist TEXT NOT NULL,
                        album TEXT NOT NULL,
                        album_artist TEXT NOT NULL,
                        track_duration_ms INTEGER NOT NULL,
                        finalized INTEGER NOT NULL,
                        approximate INTEGER NOT NULL,
                        host_id TEXT,
                        host_aliases TEXT NOT NULL,
                        first_position_ms INTEGER,
                        last_position_ms INTEGER,
                        lifecycle_id TEXT,
                        rejected_host_ids TEXT NOT NULL,
                        observed_origin_ms INTEGER,
                        path TEXT NOT NULL,
                        spans_json TEXT NOT NULL,
                        audio_fingerprint TEXT
                    )
                    """.trimIndent()
                )
                statement.executeUpdate(
                    "CREATE INDEX IF NOT EXISTS idx_live_sessions_seq ON live_sessions(seq)"
                )
                statement.executeUpdate(
                    "CREATE INDEX IF NOT EXISTS idx_live_sessions_open ON live_sessions(finalized, track_id, start_time_ms)"
                )
                statement.executeUpdate(
                    "CREATE INDEX IF NOT EXISTS idx_live_sessions_track ON live_sessions(track_id, seq)"
                )
                statement.executeUpdate(
                    "CREATE INDEX IF NOT EXISTS idx_live_sessions_rejected ON live_sessions(seq) WHERE rejected_host_ids <> '[]'"
                )
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS import_batches (
                        batch_id INTEGER PRIMARY KEY AUTOINCREMENT,
                        imported_at INTEGER NOT NULL,
                        source_name TEXT NOT NULL,
                        event_count INTEGER NOT NULL,
                        legacy_hour_count INTEGER NOT NULL,
                        legacy_track_count INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS imported_events (
                        batch_id INTEGER NOT NULL REFERENCES import_batches(batch_id) ON DELETE CASCADE,
                        seq INTEGER NOT NULL,
                        event_id TEXT NOT NULL,
                        library_id TEXT NOT NULL,
                        track_id TEXT NOT NULL,
                        title TEXT NOT NULL,
                        artist TEXT NOT NULL,
                        album TEXT NOT NULL,
                        album_artist TEXT NOT NULL,
                        track_duration_ms INTEGER NOT NULL,
                        path TEXT NOT NULL,
                        approximate INTEGER NOT NULL,
                        aliases_json TEXT NOT NULL,
                        spans_json TEXT NOT NULL,
                        precise_spans_json TEXT,
                        audio_fingerprint TEXT,
                        PRIMARY KEY (batch_id, seq)
                    )
                    """.trimIndent()
                )
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS imported_legacy_hours (
                        batch_id INTEGER NOT NULL REFERENCES import_batches(batch_id) ON DELETE CASCADE,
                        local_date TEXT NOT NULL,
                        hours_json TEXT NOT NULL,
                        PRIMARY KEY (batch_id, local_date)
                    )
                    """.trimIndent()
                )
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS imported_legacy_tracks (
                        batch_id INTEGER NOT NULL REFERENCES import_batches(batch_id) ON DELETE CASCADE,
                        track_id TEXT NOT NULL,
                        title TEXT NOT NULL,
                        artist TEXT NOT NULL,
                        album TEXT NOT NULL,
                        album_artist TEXT NOT NULL,
                        duration_ms INTEGER NOT NULL,
                        path TEXT NOT NULL,
                        play_count INTEGER NOT NULL,
                        PRIMARY KEY (batch_id, track_id)
                    )
                    """.trimIndent()
                )
                StatisticsRollups.createTables(statement)
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS track_fingerprints (
                        path TEXT PRIMARY KEY,
                        mtime_ms INTEGER NOT NULL,
                        file_size INTEGER NOT NULL,
                        audio_fingerprint TEXT,
                        file_identity TEXT NOT NULL
                    ) WITHOUT ROWID
                    """.trimIndent()
                )
                statement.executeUpdate("PRAGMA user_version = $SCHEMA_VERSION")
            }
            advanceRollupEpoch(connection)
            connection.commit()
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    data class TrackFingerprint(
        val path: String,
        val mtimeMs: Long,
        val size: Long,
        val fingerprint: String?,
        val fileIdentity: String = ""
    )

    fun readTrackFingerprints(directory: Path): Map<String, TrackFingerprint> {
        if (!Files.isRegularFile(databasePath(directory))) return emptyMap()
        return withConnection(directory) { connection ->
            val result = HashMap<String, TrackFingerprint>()
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT path, mtime_ms, file_size, audio_fingerprint, file_identity FROM track_fingerprints"
                )
                    .use { rows ->
                        while (rows.next()) {
                            val path = rows.getString(1)
                            val fingerprint = rows.getString(4)?.takeIf(AudioFingerprint::isSupported)
                            result[path] = TrackFingerprint(path, rows.getLong(2), rows.getLong(3), fingerprint, rows.getString(5))
                        }
                    }
            }
            result
        }
    }

    fun upsertTrackFingerprints(directory: Path, entries: Collection<TrackFingerprint>) {
        if (entries.isEmpty()) return
        withConnection(directory) { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement(
                    """
                    INSERT INTO track_fingerprints (path, mtime_ms, file_size, audio_fingerprint, file_identity)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(path) DO UPDATE SET mtime_ms = excluded.mtime_ms, file_size = excluded.file_size,
                        audio_fingerprint = excluded.audio_fingerprint, file_identity = excluded.file_identity
                    """.trimIndent()
                ).use { statement ->
                    for (entry in entries) {
                        statement.setString(1, Path.of(entry.path).toAbsolutePath().normalize().toString())
                        statement.setLong(2, entry.mtimeMs)
                        statement.setLong(3, entry.size)
                        statement.setNullableString(4, entry.fingerprint?.takeIf(AudioFingerprint::isSupported))
                        statement.setString(5, entry.fileIdentity)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    fun readMeta(directory: Path, key: String): String? = withConnection(directory) { connection ->
        readMetaLocked(connection, key)
    }

    private fun readMetaLocked(connection: Connection, key: String): String? {
        connection.prepareStatement("SELECT value FROM meta WHERE key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                return if (rows.next()) rows.getString(1) else null
            }
        }
    }

    private fun writeMetaLocked(connection: Connection, key: String, value: String) {
        connection.prepareStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)").use { statement ->
            statement.setString(1, key)
            statement.setString(2, value)
            statement.executeUpdate()
        }
    }

    private fun advanceRollupEpoch(connection: Connection) {
        writeMetaLocked(connection, ROLLUP_EPOCH, UUID.randomUUID().toString())
    }

    fun rollupEpoch(directory: Path): String? = withConnection(directory, ::rollupEpoch)

    private fun rollupEpoch(connection: Connection): String? =
        readMetaLocked(connection, ROLLUP_EPOCH)

    fun readRollup(directory: Path, key: StatisticsRollups.Key): Pair<StatisticsRollups.Snapshot, LegacyTotals>? =
        withConnection(directory) { connection ->
            connection.autoCommit = false
            try {
                val snapshot = if (rollupEpoch(connection) == key.epoch) StatisticsRollups.read(connection, key) else null
                val result = snapshot?.let { it to readLegacyLocked(connection) }
                connection.commit()
                result
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }

    fun writeRollup(directory: Path, key: StatisticsRollups.Key, snapshot: StatisticsRollups.Snapshot) =
        withConnection(directory) { connection ->
            connection.autoCommit = false
            try {
                if (rollupEpoch(connection) == key.epoch) StatisticsRollups.write(connection, key, snapshot)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }

    /**
     * Read-only recovery of local source UUID from an already existing database.
     * Never creates a new database file just to probe for an identity.
     */
    fun recoverLocalSource(directory: Path): String? = runCatching {
        val path = databasePath(directory)
        if (!Files.isRegularFile(path)) return@runCatching null
        withConnection(directory) { connection ->
            val stored = readMetaLocked(connection, META_SOURCE_ID)?.let(::validUuid)
            if (stored != null) return@withConnection stored
            val candidates = linkedSetOf<String>()
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT DISTINCT host_id FROM live_sessions WHERE host_id LIKE 'host:%'").use { rows ->
                    while (rows.next()) {
                        val hostId = rows.getString(1) ?: continue
                        val uuid = hostId.removePrefix("host:").substringBefore(':')
                        validUuid(uuid)?.let(candidates::add)
                    }
                }
            }
            candidates.singleOrNull()
        }
    }.getOrNull()

    private fun validUuid(text: String): String? = runCatching {
        UUID.fromString(text).toString().takeIf { it.equals(text, ignoreCase = true) }
    }.getOrNull()

    fun isLiveJsonMigrated(directory: Path): Boolean =
        readMeta(directory, META_MIGRATED_LIVE_JSON) == "1"

    data class LiveRow(
        val seq: Int,
        val session: LiveSession,
        val repaired: Boolean = false,
        val rowId: Long = Long.MAX_VALUE
    )

    enum class LiveRows(val where: String) {
        All(""),
        ById("WHERE id = ?"),
        ByTrack("WHERE track_id = ?"),
        Open("WHERE finalized = 0"),
        Rejected("WHERE rejected_host_ids <> '[]'")
    }

    fun nextLiveSequence(directory: Path): Int = withConnection(directory) { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COALESCE(MAX(seq), -1) FROM live_sessions").use { rows ->
                check(rows.next())
                Math.toIntExact(rows.getLong(1) + 1)
            }
        }
    }

    fun countLiveSessionsBefore(directory: Path, sequence: Int): Int = withConnection(directory) { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM live_sessions WHERE seq < ?").use { statement ->
            statement.setInt(1, sequence)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    fun readLiveSessions(
        directory: Path,
        selection: LiveRows,
        value: String? = null
    ): List<LiveRow> = withConnection(directory) { connection ->
        PerformanceProbe.mark("LocalStatsDb.readLiveSessions.${selection.name}")
        val result = ArrayList<LiveRow>()
        val sql = """
            SELECT id, track_id, start_time_ms, duration_ms, title, artist, album, album_artist,
                   track_duration_ms, finalized, approximate, host_id, host_aliases,
                   first_position_ms, last_position_ms, lifecycle_id, rejected_host_ids,
                   observed_origin_ms, path, spans_json, seq, rowid, audio_fingerprint
            FROM live_sessions
            ${selection.where}
            ORDER BY seq ASC, rowid ASC
        """.trimIndent()
        connection.prepareStatement(sql).use { statement ->
            if (value != null) statement.setString(1, value)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val spans = decodeSpans(rows.getString(20)).toMutableList()
                    val durationMs = rows.getLong(4)
                    require(durationMs >= 0 && spans.all { it.durationMs > 0 }) { "实时会话片段不合法" }
                    var repaired = false
                    for (index in 1 until spans.size) {
                        val previous = spans[index - 1]
                        val end = previous.startMs + previous.durationMs
                        if (spans[index].startMs < end) {
                            spans[index] = spans[index].copy(startMs = end)
                            repaired = true
                        }
                    }
                    val session = LiveSession(
                        id = rows.getString(1),
                        trackId = rows.getString(2),
                        startTimeMs = rows.getLong(3),
                        durationMs = durationMs,
                        title = rows.getString(5),
                        artist = rows.getString(6),
                        album = rows.getString(7),
                        albumArtist = rows.getString(8),
                        trackDurationMs = rows.getLong(9),
                        finalized = rows.getInt(10) != 0,
                        spans = spans,
                        approximate = repaired || rows.getInt(11) != 0,
                        hostId = rows.getString(12),
                        hostAliases = decodeStringSet(rows.getString(13)),
                        firstPositionMs = rows.getNullableLong(14),
                        lastPositionMs = rows.getNullableLong(15),
                        lifecycleId = rows.getString(16),
                        rejectedHostIds = decodeStringSet(rows.getString(17)),
                        observedOriginMs = rows.getNullableLong(18),
                        path = rows.getString(19),
                        audioFingerprint = rows.getString(23)?.takeIf(AudioFingerprint::isSupported)
                    )
                    result += LiveRow(rows.getInt(21), session, repaired, rows.getLong(22))
                }
            }
        }
        result
    }

    fun upsertLiveSessions(directory: Path, sourceId: String, entries: List<Pair<Int, LiveSession>>) {
        withConnection(directory) { connection ->
            connection.autoCommit = false
            try {
                writeMetaLocked(connection, META_SOURCE_ID, sourceId)
                if (entries.isNotEmpty()) {
                    upsertLiveSessionsLocked(connection, entries)
                    advanceRollupEpoch(connection)
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    fun migrateLiveJson(directory: Path, sourceId: String, sessions: List<LiveSession>) {
        withConnection(directory) { connection ->
            connection.autoCommit = false
            try {
                writeMetaLocked(connection, META_SOURCE_ID, sourceId)
                if (sessions.isNotEmpty()) {
                    upsertLiveSessionsLocked(connection, sessions.mapIndexed { index, session -> index to session })
                }
                writeMetaLocked(connection, META_MIGRATED_LIVE_JSON, "1")
                advanceRollupEpoch(connection)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    private fun upsertLiveSessionsLocked(connection: Connection, entries: List<Pair<Int, LiveSession>>) {
        val sql = """
            INSERT OR REPLACE INTO live_sessions (
                id, seq, track_id, start_time_ms, duration_ms, title, artist, album, album_artist,
                track_duration_ms, finalized, approximate, host_id, host_aliases,
                first_position_ms, last_position_ms, lifecycle_id, rejected_host_ids,
                observed_origin_ms, path, spans_json, audio_fingerprint
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        connection.prepareStatement(sql).use { statement ->
            var pendingBatch = 0
            for ((seq, session) in entries) {
                statement.setString(1, session.id)
                statement.setInt(2, seq)
                statement.setString(3, session.trackId)
                statement.setLong(4, session.startTimeMs)
                statement.setLong(5, session.durationMs)
                statement.setString(6, session.title)
                statement.setString(7, session.artist)
                statement.setString(8, session.album)
                statement.setString(9, session.albumArtist)
                statement.setLong(10, session.trackDurationMs)
                statement.setInt(11, if (session.finalized) 1 else 0)
                statement.setInt(12, if (session.approximate) 1 else 0)
                statement.setNullableString(13, session.hostId)
                statement.setString(14, encodeStringSet(session.hostAliases))
                statement.setNullableLong(15, session.firstPositionMs)
                statement.setNullableLong(16, session.lastPositionMs)
                statement.setNullableString(17, session.lifecycleId)
                statement.setString(18, encodeStringSet(session.rejectedHostIds))
                statement.setNullableLong(19, session.observedOriginMs)
                statement.setString(20, session.path)
                statement.setString(21, encodeSpans(session.recordedSpans()))
                statement.setNullableString(22, session.audioFingerprint?.takeIf(AudioFingerprint::isSupported))
                statement.addBatch()
                if (++pendingBatch >= 1_000) {
                    statement.executeBatch()
                    pendingBatch = 0
                }
            }
            if (pendingBatch > 0) statement.executeBatch()
        }
    }

    fun latestImportBatchId(directory: Path): Long? = withConnection(directory) { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT MAX(batch_id) FROM import_batches").use { rows ->
                if (!rows.next()) null
                else rows.getLong(1).takeUnless { rows.wasNull() }
            }
        }
    }

    fun readAllImported(directory: Path): BackupBundle = withConnection(directory) { connection ->
        val events = ArrayList<ListeningEvent>()
        val eventSql = """
            SELECT event_id, library_id, track_id, title, artist, album, album_artist,
                   track_duration_ms, path, approximate, aliases_json, spans_json, precise_spans_json, audio_fingerprint
            FROM imported_events
            ORDER BY batch_id ASC, seq ASC
        """.trimIndent()
        connection.createStatement().use { statement ->
            statement.executeQuery(eventSql).use { rows ->
                while (rows.next()) {
                    val track = TrackMeta(
                        id = rows.getString(3),
                        title = rows.getString(4),
                        artist = rows.getString(5),
                        album = rows.getString(6),
                        albumArtist = rows.getString(7),
                        durationMs = rows.getLong(8),
                        path = rows.getString(9)
                    )
                    val preciseJson = rows.getString(13)
                    events += ListeningEvent(
                        id = rows.getString(1),
                        track = track,
                        spans = decodeSpans(rows.getString(12)),
                        aliases = decodeStringSet(rows.getString(11)),
                        approximate = rows.getInt(10) != 0,
                        libraryId = rows.getString(2),
                        preciseSpans = preciseJson?.let(::decodeSpans),
                        audioFingerprint = rows.getString(14)?.takeIf(AudioFingerprint::isSupported)
                    )
                }
            }
        }

        BackupBundle(events, readLegacyLocked(connection))
    }

    private fun readLegacyLocked(connection: Connection): LegacyTotals {
        val hours = linkedMapOf<LocalDate, LongArray>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT local_date, hours_json FROM imported_legacy_hours ORDER BY batch_id ASC, local_date ASC"
            ).use { rows ->
                while (rows.next()) {
                    val date = LocalDate.parse(rows.getString(1))
                    val incoming = decodeHours(rows.getString(2))
                    val target = hours.getOrPut(date) { LongArray(24) }
                    for (hour in 0..23) target[hour] = maxOf(target[hour], incoming[hour])
                }
            }
        }

        val tracks = linkedMapOf<String, TrackMeta>()
        val counts = linkedMapOf<String, Int>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT track_id, title, artist, album, album_artist, duration_ms, path, play_count
                FROM imported_legacy_tracks
                ORDER BY batch_id ASC, track_id ASC
                """.trimIndent()
            ).use { rows ->
                while (rows.next()) {
                    val track = TrackMeta(
                        id = rows.getString(1),
                        title = rows.getString(2),
                        artist = rows.getString(3),
                        album = rows.getString(4),
                        albumArtist = rows.getString(5),
                        durationMs = rows.getLong(6),
                        path = rows.getString(7)
                    )
                    val count = rows.getInt(8)
                    val existing = tracks[track.id]
                    tracks[track.id] = if (existing == null) track else ListeningEvents.mergeTrack(existing, track)
                    counts[track.id] = maxOf(counts[track.id] ?: 0, count)
                }
            }
        }
        return LegacyTotals(hours, tracks, counts)
    }

    fun appendImportBatch(
        directory: Path,
        sourceName: String,
        events: List<ListeningEvent>,
        legacy: LegacyTotals,
        importedAt: Long = System.currentTimeMillis()
    ): Long = withConnection(directory) { connection ->
        connection.autoCommit = false
        try {
            val batchId = insertImportBatchLocked(connection, sourceName, events, legacy, importedAt)
            advanceRollupEpoch(connection)
            connection.commit()
            batchId
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    fun replaceImportedFromLegacyJson(
        directory: Path,
        signature: String,
        batches: List<Pair<String, BackupBundle>>,
        importedAt: Long = System.currentTimeMillis()
    ) = withConnection(directory) { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use { statement ->
                statement.executeUpdate("DELETE FROM import_batches")
            }
            for ((sourceName, bundle) in batches) {
                insertImportBatchLocked(connection, sourceName, bundle.events, bundle.legacy, importedAt)
            }
            writeMetaLocked(connection, META_MIGRATED_IMPORTED_SIG, signature)
            advanceRollupEpoch(connection)
            connection.commit()
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    fun deleteLatestImportBatch(directory: Path): Boolean = withConnection(directory) { connection ->
        connection.autoCommit = false
        try {
            val latest = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT MAX(batch_id) FROM import_batches").use { rows ->
                    if (!rows.next()) null
                    else rows.getLong(1).takeUnless { rows.wasNull() }
                }
            }
            if (latest == null) {
                connection.commit()
                return@withConnection false
            }
            connection.prepareStatement("DELETE FROM import_batches WHERE batch_id = ?").use { statement ->
                statement.setLong(1, latest)
                statement.executeUpdate()
            }
            advanceRollupEpoch(connection)
            connection.commit()
            true
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    private fun insertImportBatchLocked(
        connection: Connection,
        sourceName: String,
        events: List<ListeningEvent>,
        legacy: LegacyTotals,
        importedAt: Long
    ): Long {
        val batchId = connection.prepareStatement(
            """
            INSERT INTO import_batches (imported_at, source_name, event_count, legacy_hour_count, legacy_track_count)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
            Statement.RETURN_GENERATED_KEYS
        ).use { statement ->
            statement.setLong(1, importedAt)
            statement.setString(2, sourceName)
            statement.setInt(3, events.size)
            statement.setInt(4, legacy.hours.size)
            statement.setInt(5, legacy.tracks.size)
            statement.executeUpdate()
            statement.generatedKeys.use { keys ->
                check(keys.next()) { "创建导入批次失败" }
                keys.getLong(1)
            }
        }

        if (events.isNotEmpty()) {
            val sql = """
                INSERT INTO imported_events (
                    batch_id, seq, event_id, library_id, track_id, title, artist, album, album_artist,
                    track_duration_ms, path, approximate, aliases_json, spans_json, precise_spans_json, audio_fingerprint
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            connection.prepareStatement(sql).use { statement ->
                var pendingBatch = 0
                events.forEachIndexed { index, event ->
                    statement.setLong(1, batchId)
                    statement.setInt(2, index)
                    statement.setString(3, event.id)
                    statement.setString(4, event.libraryId)
                    statement.setString(5, event.track.id)
                    statement.setString(6, event.track.title)
                    statement.setString(7, event.track.artist)
                    statement.setString(8, event.track.album)
                    statement.setString(9, event.track.albumArtist)
                    statement.setLong(10, event.track.durationMs)
                    statement.setString(11, event.track.path)
                    statement.setInt(12, if (event.approximate) 1 else 0)
                    statement.setString(13, encodeStringSet(event.aliases))
                    statement.setString(14, encodeSpans(event.spans))
                    statement.setNullableString(15, event.preciseSpans?.let(::encodeSpans))
                    statement.setNullableString(16, event.audioFingerprint?.takeIf(AudioFingerprint::isSupported))
                    statement.addBatch()
                    if (++pendingBatch >= 1_000) {
                        statement.executeBatch()
                        pendingBatch = 0
                    }
                }
                if (pendingBatch > 0) statement.executeBatch()
            }
        }

        if (legacy.hours.isNotEmpty()) {
            connection.prepareStatement(
                "INSERT INTO imported_legacy_hours (batch_id, local_date, hours_json) VALUES (?, ?, ?)"
            ).use { statement ->
                legacy.hours.toSortedMap().forEach { (date, values) ->
                    statement.setLong(1, batchId)
                    statement.setString(2, date.toString())
                    statement.setString(3, encodeHours(values))
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }

        if (legacy.tracks.isNotEmpty()) {
            connection.prepareStatement(
                """
                INSERT INTO imported_legacy_tracks (
                    batch_id, track_id, title, artist, album, album_artist, duration_ms, path, play_count
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { statement ->
                legacy.tracks.forEach { (id, track) ->
                    statement.setLong(1, batchId)
                    statement.setString(2, track.id)
                    statement.setString(3, track.title)
                    statement.setString(4, track.artist)
                    statement.setString(5, track.album)
                    statement.setString(6, track.albumArtist)
                    statement.setLong(7, track.durationMs)
                    statement.setString(8, track.path)
                    statement.setInt(9, legacy.counts[id] ?: 0)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }
        return batchId
    }

    private fun encodeStringSet(values: Set<String>): String =
        if (values.isEmpty()) "[]"
        else buildJsonArray { values.sorted().forEach { add(JsonPrimitive(it)) } }.toString()

    private fun decodeStringSet(text: String): Set<String> {
        if (text == "[]" || text.isBlank()) return emptySet()
        return Json.parseToJsonElement(text).jsonArray.map { it.jsonPrimitive.content }.toSet()
    }

    private fun encodeSpans(spans: List<ListeningSpan>): String =
        if (spans.isEmpty()) "[]"
        else buildJsonArray {
            spans.forEach { span ->
                add(buildJsonArray {
                    add(JsonPrimitive(span.startMs))
                    add(JsonPrimitive(span.durationMs))
                })
            }
        }.toString()

    private fun decodeSpans(text: String): List<ListeningSpan> {
        if (text == "[]" || text.isBlank()) return emptyList()
        return Json.parseToJsonElement(text).jsonArray.map { element ->
            val pair = element.jsonArray
            ListeningSpan(pair[0].jsonPrimitive.long, pair[1].jsonPrimitive.long)
        }
    }

    private fun encodeHours(hours: LongArray): String =
        buildJsonArray { hours.forEach { add(JsonPrimitive(it)) } }.toString()

    private fun decodeHours(text: String): LongArray {
        val array = Json.parseToJsonElement(text).jsonArray
        require(array.size == 24) { "小时数据必须为 24 项" }
        return LongArray(24) { index -> array[index].jsonPrimitive.long }
    }

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun PreparedStatement.setNullableLong(index: Int, value: Long?) {
        if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)
    }

    private fun java.sql.ResultSet.getNullableLong(index: Int): Long? {
        val value = getLong(index)
        return if (wasNull()) null else value
    }
}
