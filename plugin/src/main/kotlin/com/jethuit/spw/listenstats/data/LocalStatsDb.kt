package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.lang.invoke.MethodHandles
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
    internal const val SCHEMA_VERSION = 6
    const val MIGRATION_FOLDER = "migration-backups"
    private const val ROLLUP_EPOCH = "rollup_inputs_epoch"

    // A first play can be shorter than the autosave interval. Resolve the first-write
    // classes while the plugin archive is still available, without writing a dummy row.
    init {
        val lookup = MethodHandles.lookup()
        lookup.ensureInitialized(SessionPayload::class.java)
        lookup.ensureInitialized(SessionPayload.Writer::class.java)
        lookup.ensureInitialized(ListeningSpan::class.java)
        lookup.ensureInitialized(AudioFingerprint::class.java)
    }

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
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA wal_autocheckpoint=256")
                statement.execute("PRAGMA journal_size_limit=1048576")
            }
            ensureSchema(connection, path)
            // Reclaim a large WAL left by earlier builds. Never wait for another reader to finish.
            if (path.resolveSibling("$FILE_NAME-wal").toFile().length() > 1_048_576L) {
                runCatching {
                    connection.createStatement().use { sql ->
                        sql.execute("PRAGMA busy_timeout=0")
                        try { sql.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
                        finally { sql.execute("PRAGMA busy_timeout=4000") }
                    }
                }.onFailure { PluginLog.error("deferred WAL checkpoint", it) }
            }
            activeConnection = connection
            activePath = path
            return connection
        } catch (failure: Throwable) {
            runCatching { connection.close() }
            throw failure
        }
    }

    private fun backupBeforeUpgrade(connection: Connection, path: Path, version: Int) {
        val folder = Files.createDirectories(path.resolveSibling(MIGRATION_FOLDER))
        val temporary = Files.createTempFile(folder, ".listen-stats-", ".tmp")
        try {
            // VACUUM INTO includes committed WAL pages, unlike copying the main file.
            connection.prepareStatement("VACUUM INTO ?").use { statement ->
                statement.setString(1, temporary.toString())
                statement.execute()
            }
            SqliteDriver.openReadOnly(temporary).use { backup ->
                backup.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA quick_check").use { result ->
                        check(result.next() && result.getString(1) == "ok") { "统计数据库升级前副本校验失败" }
                    }
                }
            }
            val target = folder.resolve("listen-stats-v$version-${UUID.randomUUID()}.db")
            Files.move(temporary, target)
            PluginLog.info("Saved pre-upgrade database at $target")
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun ensureSchema(connection: Connection, path: Path) {
        val currentVersion = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA user_version").use { rows ->
                if (rows.next()) rows.getInt(1) else 0
            }
        }
        if (currentVersion > SCHEMA_VERSION) {
            error("本地统计数据库版本过新 (v$currentVersion)，请更新插件")
        }
        if (currentVersion == SCHEMA_VERSION) return
        val existing = currentVersion > 0 || connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' LIMIT 1").use { it.next() }
        }
        if (existing) backupBeforeUpgrade(connection, path, currentVersion)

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
                statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS imported_event_fingerprints (
                        batch_id INTEGER NOT NULL REFERENCES import_batches(batch_id) ON DELETE CASCADE,
                        seq INTEGER NOT NULL,
                        source_batch_id INTEGER NOT NULL CHECK (source_batch_id < batch_id),
                        source_seq INTEGER NOT NULL,
                        audio_fingerprint TEXT NOT NULL,
                        PRIMARY KEY (batch_id, seq),
                        FOREIGN KEY (source_batch_id, source_seq) REFERENCES imported_events(batch_id, seq)
                    ) WITHOUT ROWID
                """.trimIndent())
                statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS idx_imported_event_fingerprint_source
                    ON imported_event_fingerprints(source_batch_id, source_seq)
                """.trimIndent())
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_imported_event_id ON imported_events(event_id)")
                SessionPayload.upgrade(connection)
                statement.executeUpdate("DELETE FROM statistics_rollup_snapshot")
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

    /** Standalone state changes may replace the last on-disk copy of a legacy file. */
    fun saveMeta(directory: Path, key: String, value: String?) = withConnection(directory) { connection ->
        check(connection.autoCommit)
        connection.createStatement().use { sql ->
            sql.execute("PRAGMA synchronous=FULL")
            try {
                if (value == null) {
                    connection.prepareStatement("DELETE FROM meta WHERE key = ?").use { delete ->
                        delete.setString(1, key)
                        delete.executeUpdate()
                    }
                } else {
                    writeMetaLocked(connection, key, value)
                }
                check(readMetaLocked(connection, key) == value) { "本地状态写入校验失败" }
            } finally {
                sql.execute("PRAGMA synchronous=NORMAL")
            }
        }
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

    /** Inspect only. An archive preview must never create or upgrade a database. */
    fun migratedFiles(directory: Path): Set<String> = SqliteDriver.openReadOnly(databasePath(directory)).use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("PRAGMA user_version").use { rows ->
                check(rows.next() && rows.getInt(1) == SCHEMA_VERSION) { "统计数据库尚未完成升级，未归档任何文件" }
            }
        }
        buildSet {
            if (readMetaLocked(db, META_MIGRATED_LIVE_JSON) == "1") add("live-sessions.json")
            if (!readMetaLocked(db, META_MIGRATED_IMPORTED_SIG).isNullOrBlank()) addAll(BackupService.legacyImportFiles)
        }
    }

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
        Rejected("WHERE id IN (SELECT session_key FROM session_links WHERE batch_id = 0 AND rejected = 1)")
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
        value: String? = null,
        onInvalidRow: (id: String, seq: Int) -> Unit = { _, seq -> PluginLog.error("invalid live session at seq=$seq") }
    ): List<LiveRow> = withConnection(directory) { connection ->
        PerformanceProbe.mark("LocalStatsDb.readLiveSessions.${selection.name}")
        val result = ArrayList<LiveRow>()
        val sql = """
            SELECT id, track_id, start_time_ms, duration_ms, title, artist, album, album_artist,
                   track_duration_ms, finalized, approximate, host_id, host_aliases,
                   first_position_ms, last_position_ms, lifecycle_id, rejected_host_ids,
                   observed_origin_ms, path, spans_json, seq, rowid, audio_fingerprint, span_count, precise_count, link_count
            FROM live_sessions
            ${selection.where}
            ORDER BY seq ASC, rowid ASC
        """.trimIndent()
        SessionPayload.Reader(connection).use { reader ->
            connection.prepareStatement(sql).use { statement ->
                if (value != null) statement.setString(1, value)
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        val durationMs: Long
                        val payload: SessionPayload
                        try {
                            durationMs = rows.getString(4).toLong()
                            require(rows.getString(20) == "[]" && rows.getString(13) == "[]" && rows.getString(17) == "[]")
                            payload = reader.read(0, rows.getString(1), rows.getInt(24), rows.getInt(25), rows.getInt(26))
                            payload.validateLive(durationMs)
                        } catch (_: IllegalArgumentException) {
                            onInvalidRow(rows.getString(1), rows.getInt(21))
                            continue
                        }
                        // Only repair clock placement after validating the original total.
                        val spans = payload.spans.toMutableList()
                        val repaired = repairClockOverlaps(spans)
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
                            hostAliases = payload.aliases,
                            firstPositionMs = rows.getNullableLong(14),
                            lastPositionMs = rows.getNullableLong(15),
                            lifecycleId = rows.getString(16),
                            rejectedHostIds = payload.rejected,
                            observedOriginMs = rows.getNullableLong(18),
                            path = rows.getString(19),
                            audioFingerprint = rows.getString(23)?.takeIf(AudioFingerprint::isSupported)
                        )
                        result += LiveRow(rows.getInt(21), session, repaired, rows.getLong(22))
                    }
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
                observed_origin_ms, path, spans_json, audio_fingerprint, span_count, precise_count, link_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        SessionPayload.Writer(connection).use { writer ->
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
                    statement.setString(14, "[]")
                    statement.setNullableLong(15, session.firstPositionMs)
                    statement.setNullableLong(16, session.lastPositionMs)
                    statement.setNullableString(17, session.lifecycleId)
                    statement.setString(18, "[]")
                    statement.setNullableLong(19, session.observedOriginMs)
                    statement.setString(20, session.path)
                    val payload = SessionPayload(session.recordedSpans(), session.hostAliases, session.rejectedHostIds)
                    payload.validateLive(session.durationMs)
                    writer.replaceLive(session.id, payload)
                    payload.bindCounts(statement, 23)
                    statement.setString(21, "[]")
                    statement.setNullableString(22, session.audioFingerprint?.takeIf(AudioFingerprint::isSupported))
                    statement.addBatch()
                    if (++pendingBatch >= 1_000) {
                        statement.executeBatch()
                        writer.flush()
                        pendingBatch = 0
                    }
                }
                if (pendingBatch > 0) statement.executeBatch()
                writer.flush()
            }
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
        var skipped = forEachImportedEvent(connection) { event, _, _ -> events.add(event) }
        val legacy = readLegacyLocked(connection) { skipped++ }
        if (skipped > 0) PluginLog.error("skipped $skipped unreadable import batch rows; originals preserved")
        BackupBundle(events, legacy, skipped)
    }

    private fun forEachImportedEvent(
        connection: Connection,
        eventIds: List<String>? = null,
        visit: (ListeningEvent, Long, Int) -> Unit
    ): Int {
        val filter = eventIds?.indices?.joinToString(",") { "?${it + 1}" }?.let { "WHERE e.event_id IN ($it)" }.orEmpty()
        // For a small import, find the full rows first, then look up their fingerprint references.
        val references = if (eventIds == null) "imported_event_fingerprints f LEFT JOIN imported_events e"
            else "imported_events e CROSS JOIN imported_event_fingerprints f"
        val columns = """e.event_id, e.library_id, e.track_id, e.title, e.artist, e.album, e.album_artist,
                         e.track_duration_ms, e.path, e.approximate, e.aliases_json, e.spans_json, e.precise_spans_json"""
        val source = "e.batch_id AS owner_batch, e.seq AS owner_seq, e.span_count, e.precise_count, e.link_count"
        val eventSql = """
            SELECT $columns, e.audio_fingerprint, e.batch_id AS batch_id, e.seq AS seq, 0, $source
            FROM imported_events e $filter
            UNION ALL
            SELECT $columns, f.audio_fingerprint, f.batch_id, f.seq, 1, $source
            FROM $references ON e.batch_id = f.source_batch_id AND e.seq = f.source_seq
            $filter
            ${if (eventIds == null) "ORDER BY batch_id, seq" else ""}
        """.trimIndent()
        var skipped = 0
        SessionPayload.Reader(connection).use { reader ->
            connection.prepareStatement(eventSql).use { statement ->
                eventIds?.forEachIndexed { index, id -> statement.setString(index + 1, id) }
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        val event = try {
                            val id = requireNotNull(rows.getString(1)) { "指纹引用缺少原记录" }
                            val libraryId = rows.getString(2)
                            require(id.isNotBlank() && id.length <= 16_384)
                            UUID.fromString(libraryId)
                            val fingerprint = rows.getString(14)?.takeIf(AudioFingerprint::isSupported)
                            require(rows.getInt(17) == 0 || fingerprint != null)
                            val track = TrackMeta(
                                id = rows.getString(3),
                                title = rows.getString(4),
                                artist = rows.getString(5),
                                album = rows.getString(6),
                                albumArtist = rows.getString(7),
                                durationMs = rows.getString(8).toLong(),
                                path = rows.getString(9)
                            )
                            require(BackupCodec.validTrack(track))
                            require(rows.getString(11) == "[]" && rows.getString(12) == "[]" && rows.getString(13) == null)
                            val payload = reader.read(rows.getLong(18), rows.getString(19),
                                rows.getInt(20), rows.getInt(21), rows.getInt(22))
                            ListeningEvent(
                                id = id,
                                track = track,
                                spans = payload.spans,
                                aliases = payload.aliases,
                                approximate = when (rows.getString(10)) {
                                    "0" -> false
                                    "1" -> true
                                    else -> throw IllegalArgumentException("无效的近似记录标记")
                                },
                                libraryId = libraryId,
                                preciseSpans = payload.precise,
                                audioFingerprint = fingerprint
                            )
                        } catch (_: IllegalArgumentException) {
                            skipped++
                            continue
                        }
                        visit(event, rows.getLong(15), rows.getInt(16))
                    }
                }
            }
        }
        return skipped
    }

    private fun readLegacyLocked(connection: Connection, onInvalidRow: () -> Unit = { error("旧版导入汇总损坏") }): LegacyTotals {
        val hours = linkedMapOf<LocalDate, LongArray>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT local_date, hours_json FROM imported_legacy_hours ORDER BY batch_id ASC, local_date ASC"
            ).use { rows ->
                while (rows.next()) {
                    val date = try {
                        LocalDate.parse(rows.getString(1))
                    } catch (_: java.time.format.DateTimeParseException) {
                        onInvalidRow()
                        continue
                    }
                    val incoming = try {
                        decodeHours(rows.getString(2)).also { hours ->
                            require(date.year in 1970..9999 && hours.all { it in 0..86_400_000L })
                        }
                    } catch (_: IllegalArgumentException) {
                        onInvalidRow()
                        continue
                    }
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
                        durationMs = rows.getString(6).toLongOrNull() ?: -1L,
                        path = rows.getString(7)
                    )
                    val count = rows.getString(8).toIntOrNull()
                    if (!BackupCodec.validTrack(track) || count == null || count < 0) {
                        onInvalidRow()
                        continue
                    }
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
    ): Long = appendImport(directory, sourceName, importedAt) { accept ->
        events.forEach(accept)
        legacy
    }

    fun appendImport(
        directory: Path,
        sourceName: String,
        importedAt: Long = System.currentTimeMillis(),
        read: ((ListeningEvent) -> Unit) -> LegacyTotals
    ): Long = withConnection(directory) { connection ->
        connection.autoCommit = false
        try {
            val batchId = createBatch(connection, sourceName, importedAt)
            val chunk = ArrayList<ListeningEvent>(400)
            var written = 0
            fun flush() {
                if (chunk.isEmpty()) return
                val missing = chunk.toHashSet()
                val wanted = chunk.asSequence().filter { it.audioFingerprint != null }
                    .map { it.copy(audioFingerprint = null) }.toHashSet()
                val sources = HashMap<ListeningEvent, ImportRow>()
                forEachImportedEvent(connection, chunk.map { it.id }.distinct()) { event, sourceBatch, seq ->
                    missing.remove(event)
                    if (sourceBatch < batchId && wanted.remove(event)) sources[event] = ImportRow(sourceBatch, seq)
                }
                val additions = chunk.filter { it in missing }
                insertEvents(connection, batchId, written, additions, sources)
                written += additions.size
                chunk.clear()
            }
            val legacy = read { event ->
                chunk.add(event)
                if (chunk.size == 400) flush()
            }
            flush()
            finishBatch(connection, batchId, written, legacy)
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

    fun canMigrateImports(directory: Path): Boolean =
        !Files.isRegularFile(databasePath(directory)) || withConnection(directory, ::canMigrateImports)

    private fun canMigrateImports(connection: Connection): Boolean {
        if (readMetaLocked(connection, META_MIGRATED_IMPORTED_SIG) != null) return false
        // AUTOINCREMENT retains the last batch ID even after the user undoes every import.
        return connection.createStatement().use { statement ->
            statement.executeQuery("""
                SELECT NOT EXISTS (SELECT 1 FROM import_batches)
                   AND NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'import_batches' AND seq > 0)
            """.trimIndent()).use { rows ->
                check(rows.next())
                rows.getBoolean(1)
            }
        }
    }

    fun migrateImportedJson(
        directory: Path,
        signature: String,
        batches: List<Pair<String, BackupBundle>>,
        importedAt: Long = System.currentTimeMillis()
    ): Boolean = withConnection(directory) { connection ->
        connection.autoCommit = false
        try {
            if (!canMigrateImports(connection)) {
                connection.commit()
                return@withConnection false
            }
            for ((sourceName, bundle) in batches) {
                val batchId = createBatch(connection, sourceName, importedAt)
                insertEvents(connection, batchId, 0, bundle.events, emptyMap())
                finishBatch(connection, batchId, bundle.events.size, bundle.legacy)
            }
            writeMetaLocked(connection, META_MIGRATED_IMPORTED_SIG, signature)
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

    private data class ImportRow(val batchId: Long, val seq: Int)

    private fun createBatch(connection: Connection, sourceName: String, importedAt: Long): Long {
        return connection.prepareStatement(
            """
            INSERT INTO import_batches (imported_at, source_name, event_count, legacy_hour_count, legacy_track_count)
            VALUES (?, ?, 0, 0, 0)
            """.trimIndent(),
            Statement.RETURN_GENERATED_KEYS
        ).use { statement ->
            statement.setLong(1, importedAt)
            statement.setString(2, sourceName)
            statement.executeUpdate()
            statement.generatedKeys.use { keys ->
                check(keys.next()) { "创建导入批次失败" }
                keys.getLong(1)
            }
        }
    }

    private fun insertEvents(
        connection: Connection, batchId: Long, offset: Int,
        events: List<ListeningEvent>, sources: Map<ListeningEvent, ImportRow>
    ) {
        if (events.isEmpty()) return
        val sql = """
            INSERT INTO imported_events (
                batch_id, seq, event_id, library_id, track_id, title, artist, album, album_artist,
                track_duration_ms, path, approximate, aliases_json, spans_json, precise_spans_json, audio_fingerprint,
                span_count, precise_count, link_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        val referenceSql = """
            INSERT INTO imported_event_fingerprints (batch_id, seq, source_batch_id, source_seq, audio_fingerprint)
            VALUES (?, ?, ?, ?, ?)
        """.trimIndent()
        SessionPayload.Writer(connection).use { writer ->
            connection.prepareStatement(sql).use { statement ->
                connection.prepareStatement(referenceSql).use { reference ->
                    events.forEachIndexed { index, event ->
                        val seq = offset + index
                        val fingerprint = event.audioFingerprint?.takeIf(AudioFingerprint::isSupported)
                        val source = if (fingerprint == null || sources.isEmpty()) null
                            else sources[event.copy(audioFingerprint = null)]
                        if (source == null) {
                            val payload = SessionPayload(event.spans, event.aliases, precise = event.preciseSpans)
                            writer.insert(batchId, seq.toString(), payload)
                            statement.addFullImportEvent(batchId, seq, event, fingerprint, payload)
                        } else {
                            reference.setLong(1, batchId)
                            reference.setInt(2, seq)
                            reference.setLong(3, source.batchId)
                            reference.setInt(4, source.seq)
                            reference.setString(5, fingerprint)
                            reference.addBatch()
                        }
                        if ((index + 1) % 1_000 == 0 || index == events.lastIndex) {
                            statement.executeBatch()
                            reference.executeBatch()
                            writer.flush()
                        }
                    }
                }
            }
        }
    }

    private fun finishBatch(connection: Connection, batchId: Long, written: Int, legacy: LegacyTotals) {
        connection.prepareStatement("""
            UPDATE import_batches SET event_count=?, legacy_hour_count=?, legacy_track_count=? WHERE batch_id=?
        """.trimIndent()).use { statement ->
            statement.setInt(1, written)
            statement.setInt(2, legacy.hours.size)
            statement.setInt(3, legacy.tracks.size)
            statement.setLong(4, batchId)
            statement.executeUpdate()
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
    }

    private fun PreparedStatement.addFullImportEvent(batchId: Long, seq: Int, event: ListeningEvent, fingerprint: String?, payload: SessionPayload) {
        setLong(1, batchId)
        setInt(2, seq)
        setString(3, event.id)
        setString(4, event.libraryId)
        setString(5, event.track.id)
        setString(6, event.track.title)
        setString(7, event.track.artist)
        setString(8, event.track.album)
        setString(9, event.track.albumArtist)
        setLong(10, event.track.durationMs)
        setString(11, event.track.path)
        setInt(12, if (event.approximate) 1 else 0)
        setString(13, "[]")
        setString(14, "[]")
        setNullableString(15, null)
        setNullableString(16, fingerprint)
        payload.bindCounts(this, 17)
        addBatch()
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
