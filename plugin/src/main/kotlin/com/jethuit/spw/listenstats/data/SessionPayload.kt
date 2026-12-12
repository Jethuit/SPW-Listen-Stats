package com.jethuit.spw.listenstats.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.sql.Connection
import java.sql.PreparedStatement

/**
 * Batch zero belongs to the recorder (key = live UUID). Positive batches own full
 * imported rows (key = sequence in that batch). Fingerprint references reuse their source.
 */
internal data class SessionPayload(
    val spans: List<ListeningSpan>,
    val aliases: Set<String>,
    val rejected: Set<String> = emptySet(),
    val precise: List<ListeningSpan>? = null
) {
    fun bindCounts(statement: PreparedStatement, first: Int) {
        statement.setInt(first, spans.size)
        statement.setInt(first + 1, precise?.size ?: -1)
        statement.setInt(first + 2, aliases.size + rejected.size)
    }

    fun validateLive(duration: Long) {
        require(precise == null && duration >= 0 && spans.sumOf { it.durationMs } == duration) {
            "实时会话总时长与片段不一致"
        }
    }

    class Reader(connection: Connection) : AutoCloseable {
        private val intervals = connection.prepareStatement("""
            SELECT precise, position, start_ms, duration_ms FROM listening_spans
            WHERE batch_id = ? AND session_key = ? ORDER BY precise, position
        """.trimIndent())
        private val links = connection.prepareStatement("""
            SELECT rejected, alias FROM session_links WHERE batch_id = ? AND session_key = ?
        """.trimIndent())

        fun read(batch: Long, key: String, count: Int, exactCount: Int, linkCount: Int): SessionPayload {
            require(count >= 0 && exactCount >= -1 && linkCount >= 0)
            val spans = mutableListOf<ListeningSpan>()
            val precise = if (exactCount < 0) null else mutableListOf<ListeningSpan>()
            intervals.setLong(1, batch)
            intervals.setString(2, key)
            intervals.executeQuery().use { rows ->
                while (rows.next()) {
                    val target = when (rows.getInt(1)) {
                        0 -> spans
                        1 -> requireNotNull(precise)
                        else -> throw IllegalArgumentException("片段类型错误")
                    }
                    require(rows.getInt(2) == target.size)
                    target.add(ListeningSpan(rows.getString(3).toLong(), rows.getString(4).toLong()))
                }
            }
            require(spans.size == count && (precise?.size ?: -1) == exactCount)
            BackupCodec.validateSpans(spans, allowClockCorrection = batch == 0L)
            if (precise != null) BackupCodec.validateSpans(precise)
            val aliases = linkedSetOf<String>()
            val rejected = linkedSetOf<String>()
            if (linkCount > 0) {
                links.setLong(1, batch)
                links.setString(2, key)
                links.executeQuery().use { rows ->
                    while (rows.next()) {
                        val alias = rows.getString(2)
                        require(alias.isNotBlank() && alias.length <= 500)
                        if (rows.getInt(1) == 0) aliases.add(alias) else rejected.add(alias)
                    }
                }
            }
            require(aliases.size + rejected.size == linkCount)
            require(batch == 0L || (rejected.isEmpty() && aliases.size <= 100))
            return SessionPayload(spans, aliases, rejected, precise)
        }

        override fun close() {
            intervals.close()
            links.close()
        }
    }

    class Writer(connection: Connection) : AutoCloseable {
        private val intervals = connection.prepareStatement("INSERT INTO listening_spans VALUES (?, ?, ?, ?, ?, ?)")
        private val links = connection.prepareStatement("INSERT INTO session_links VALUES (?, ?, ?, ?)")
        private val clearSpans = connection.prepareStatement("DELETE FROM listening_spans WHERE batch_id = 0 AND session_key = ?")
        private val clearLinks = connection.prepareStatement("DELETE FROM session_links WHERE batch_id = 0 AND session_key = ?")

        fun replaceLive(id: String, payload: SessionPayload) {
            clearSpans.setString(1, id)
            clearSpans.executeUpdate()
            clearLinks.setString(1, id)
            clearLinks.executeUpdate()
            insert(0, id, payload)
        }

        fun insert(batch: Long, key: String, payload: SessionPayload) {
            fun addSpans(values: List<ListeningSpan>, precise: Boolean) {
                values.forEachIndexed { index, span ->
                    intervals.setLong(1, batch)
                    intervals.setString(2, key)
                    intervals.setBoolean(3, precise)
                    intervals.setInt(4, index)
                    intervals.setLong(5, span.startMs)
                    intervals.setLong(6, span.durationMs)
                    intervals.addBatch()
                    if ((index + 1) % 1000 == 0) intervals.executeBatch()
                }
            }
            fun addLinks(values: Set<String>, rejected: Boolean) {
                for (alias in values) {
                    links.setLong(1, batch)
                    links.setString(2, key)
                    links.setBoolean(3, rejected)
                    links.setString(4, alias)
                    links.addBatch()
                }
            }
            addSpans(payload.spans, false)
            payload.precise?.let { addSpans(it, true) }
            addLinks(payload.aliases, false)
            addLinks(payload.rejected, true)
        }

        fun flush() {
            intervals.executeBatch()
            links.executeBatch()
        }

        override fun close() {
            intervals.close()
            links.close()
            clearSpans.close()
            clearLinks.close()
        }
    }

    companion object {
        fun upgrade(connection: Connection) {
            connection.createStatement().use { sql ->
                sql.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS listening_spans (
                        batch_id INTEGER NOT NULL, session_key TEXT NOT NULL,
                        precise INTEGER NOT NULL CHECK(precise IN (0, 1)), position INTEGER NOT NULL,
                        start_ms INTEGER NOT NULL, duration_ms INTEGER NOT NULL,
                        PRIMARY KEY (batch_id, session_key, precise, position)
                    ) WITHOUT ROWID
                """.trimIndent())
                sql.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS session_links (
                        batch_id INTEGER NOT NULL, session_key TEXT NOT NULL,
                        rejected INTEGER NOT NULL CHECK(rejected IN (0, 1)), alias TEXT NOT NULL,
                        PRIMARY KEY (batch_id, session_key, rejected, alias)
                    ) WITHOUT ROWID
                """.trimIndent())
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS idx_session_alias ON session_links(alias, rejected)")
                sql.executeUpdate("""
                    CREATE TRIGGER IF NOT EXISTS delete_batch_details AFTER DELETE ON import_batches BEGIN
                        DELETE FROM listening_spans WHERE batch_id = OLD.batch_id;
                        DELETE FROM session_links WHERE batch_id = OLD.batch_id;
                    END
                """.trimIndent())
                sql.executeUpdate("DROP INDEX IF EXISTS idx_live_sessions_rejected")
                sql.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS idx_rejected_links ON session_links(session_key)
                    WHERE batch_id = 0 AND rejected = 1
                """.trimIndent())
            }
            migrate(connection, live = true)
            migrate(connection, live = false)
            // A recovery tool may edit a damaged row outside our epoch-managed transactions.
            // Never serve a persisted total after such an edit.
            connection.createStatement().use { sql ->
                for (table in listOf("live_sessions", "imported_events", "imported_event_fingerprints",
                    "listening_spans", "session_links", "imported_legacy_hours", "imported_legacy_tracks")) {
                    for (action in listOf("UPDATE", "DELETE", "INSERT")) {
                        sql.executeUpdate("""
                            CREATE TRIGGER IF NOT EXISTS invalidate_${table}_$action AFTER $action ON $table
                            WHEN EXISTS (SELECT 1 FROM statistics_rollup_snapshot)
                            BEGIN DELETE FROM statistics_rollup_snapshot; END
                        """.trimIndent())
                    }
                }
            }
        }

        private fun migrate(connection: Connection, live: Boolean) {
            val table = if (live) "live_sessions" else "imported_events"
            connection.createStatement().use { sql ->
                sql.executeQuery("PRAGMA table_info($table)").use { columns ->
                    while (columns.next()) if (columns.getString("name") == "span_count") return
                }
                // -1 marks a damaged legacy row. Leave its original fields untouched for recovery.
                sql.executeUpdate("ALTER TABLE $table ADD COLUMN span_count INTEGER NOT NULL DEFAULT -1")
                sql.executeUpdate("ALTER TABLE $table ADD COLUMN precise_count INTEGER NOT NULL DEFAULT -1")
                sql.executeUpdate("ALTER TABLE $table ADD COLUMN link_count INTEGER NOT NULL DEFAULT 0")
            }
            val fields = if (live) "0, id, host_aliases, rejected_host_ids, NULL, duration_ms"
                else "batch_id, seq, aliases_json, '[]', precise_spans_json, NULL"
            val clear = if (live) "host_aliases = '[]', rejected_host_ids = '[]'"
                else "aliases_json = '[]', precise_spans_json = NULL"
            val select = "SELECT rowid, spans_json, $fields FROM $table WHERE rowid > ? ORDER BY rowid LIMIT 400"
            val update = "UPDATE $table SET span_count=?, precise_count=?, link_count=?, spans_json='[]', $clear WHERE rowid=?"
            Writer(connection).use { writer ->
                connection.prepareStatement(update).use { save ->
                    connection.prepareStatement(select).use { query ->
                        var cursor = Long.MIN_VALUE
                        while (true) {
                            val previous = cursor
                            query.setLong(1, cursor)
                            query.executeQuery().use { rows ->
                                while (rows.next()) {
                                    cursor = rows.getLong(1)
                                    val payload = try {
                                        SessionPayload(
                                            BackupCodec.parseSpans(Json.parseToJsonElement(rows.getString(2)).jsonArray,
                                                allowClockCorrection = live),
                                            BackupCodec.parseAliases(Json.parseToJsonElement(rows.getString(5)).jsonArray),
                                            BackupCodec.parseAliases(Json.parseToJsonElement(rows.getString(6)).jsonArray),
                                            rows.getString(7)?.let { BackupCodec.parseSpans(Json.parseToJsonElement(it).jsonArray) }
                                        ).also { if (live) it.validateLive(rows.getString(8).toLong()) }
                                    } catch (_: IllegalArgumentException) {
                                        continue
                                    }
                                    writer.insert(rows.getLong(3), rows.getString(4), payload)
                                    payload.bindCounts(save, 1)
                                    save.setLong(4, cursor)
                                    save.addBatch()
                                }
                            }
                            if (cursor == previous) break
                            writer.flush()
                            save.executeBatch()
                        }
                    }
                }
            }
        }
    }
}
