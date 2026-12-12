package com.jethuit.spw.listenstats.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Statement
import java.time.LocalDate
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Rebuildable cache of canonical statistics before applying the v1 lower bound. */
internal object StatisticsRollups {
    data class Key(
        val hostDigest: String,
        val epoch: String,
        val sourceId: String,
        val zone: String,
        val statisticsStart: Long,
        val fingerprintToken: String? = null
    ) {
        // Bump the format when canonical statistics or the event layout changes.
        val identity: String
            get() = listOf("4", hostDigest, epoch, sourceId, zone, statisticsStart.toString(),
                fingerprintToken.orEmpty()).joinToString("|")
    }

    data class Snapshot(
        val visibility: Map<String, Boolean>,
        val tracks: Map<String, TrackMeta>,
        val playCounts: Map<String, Int>,
        val trackDurations: Map<String, Long>,
        val hours: Map<LocalDate, LongArray>,
        val eventCount: Int,
        val encodedEvents: ByteArray,
        val bridgedTrackIds: Map<String, String>,
        val fingerprintFiles: Map<String, TrackFingerprintIndex.FileStamp?>
    ) {
        fun restore(base: StatsData, paths: TrackVisibility.Snapshot): StatsData {
            val hidden = base.tracks.values.filterNot(paths::isVisible).mapTo(HashSet()) { it.id }
            val listens = when {
                base.statisticsStart != 0L -> emptyList()
                hidden.isEmpty() -> base.listens
                else -> base.listens.filterNot { it.trackId in hidden }
            }
            return base.copy(
                listens = listens,
                sourceHistory = HostHistory(base.listens, base.tracks),
                tracks = tracks,
                dailyMillis = hours.mapValues { it.value.sum() },
                hourlyMillis = hours,
                playCounts = playCounts,
                events = StoredEvents(eventCount, encodedEvents, base),
                missingHostTrackIds = base.listens.asSequence().map { it.trackId }.filter { it !in base.tracks }.toSet() -
                    bridgedTrackIds.values.toSet(),
                trackDurations = trackDurations,
                bridgedTrackIds = bridgedTrackIds
            )
        }
    }

    fun createTables(statement: Statement) {
        statement.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS statistics_rollup_snapshot (
                slot INTEGER PRIMARY KEY CHECK (slot = 1),
                input_key TEXT NOT NULL,
                visibility_json TEXT NOT NULL,
                event_count INTEGER NOT NULL,
                events_gzip BLOB NOT NULL,
                events_digest BLOB NOT NULL
            )
            """.trimIndent()
        )
        statement.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS canonical_track_totals (
                seq INTEGER PRIMARY KEY, track_id TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
                artist TEXT NOT NULL, album TEXT NOT NULL, album_artist TEXT NOT NULL,
                duration_ms INTEGER NOT NULL, path TEXT NOT NULL, play_count INTEGER NOT NULL,
                listening_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        statement.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS daily_hourly_rollups (
                seq INTEGER PRIMARY KEY, epoch_day INTEGER NOT NULL UNIQUE, hours BLOB NOT NULL
            )
            """.trimIndent()
        )
    }

    fun capture(
        data: StatsData,
        visibility: TrackVisibility.Snapshot,
        fingerprintFiles: Map<String, TrackFingerprintIndex.FileStamp?> = emptyMap()
    ): Snapshot =
        Snapshot(visibility.checkedPaths(), data.tracks, data.playCounts, data.trackDurations,
            data.hourlyMillis, data.events.size, encodeEvents(data), data.bridgedTrackIds, fingerprintFiles)

    fun read(connection: Connection, key: Key): Snapshot? {
        val (inputs, eventCount, encodedEvents) = connection.prepareStatement(
            "SELECT visibility_json, event_count, events_gzip, events_digest FROM statistics_rollup_snapshot WHERE input_key = ?"
        ).use { statement ->
            statement.setString(1, key.identity)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return null
                val bytes = rows.getBytes(3)
                if (!MessageDigest.isEqual(digest(bytes), rows.getBytes(4))) return null
                Triple(Json.parseToJsonElement(rows.getString(1)).jsonObject, rows.getInt(2), bytes)
            }
        }
        val tracks = linkedMapOf<String, TrackMeta>()
        val counts = linkedMapOf<String, Int>()
        val durations = linkedMapOf<String, Long>()
        val hours = linkedMapOf<LocalDate, LongArray>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT track_id, title, artist, album, album_artist, duration_ms, path, play_count, listening_ms
                FROM canonical_track_totals ORDER BY seq
                """.trimIndent()
            ).use { rows ->
                while (rows.next()) {
                    val id = rows.getString(1)
                    tracks[id] = TrackMeta(id, rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getString(5), rows.getLong(6), rows.getString(7))
                    val count = rows.getInt(8)
                    if (count > 0) counts[id] = count
                    val millis = rows.getLong(9)
                    if (millis > 0L) durations[id] = millis
                }
            }
            statement.executeQuery("SELECT epoch_day, hours FROM daily_hourly_rollups ORDER BY seq").use { rows ->
                while (rows.next()) {
                    val bytes = rows.getBytes(2)
                    if (bytes.size != 24 * Long.SIZE_BYTES) return null
                    val buffer = ByteBuffer.wrap(bytes)
                    hours[LocalDate.ofEpochDay(rows.getLong(1))] = LongArray(24) { buffer.long }
                }
            }
        }
        val visibility = inputs.getValue("visibility").jsonObject.mapValues { it.value.jsonPrimitive.boolean }
        val bridge = inputs.getValue("bridgedTrackIds").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val fingerprintFiles = inputs.getValue("fingerprintFiles").jsonObject.mapValues { (_, value) ->
            if (value == JsonNull) null else {
                val (mtime, size, identity) = value.jsonArray
                TrackFingerprintIndex.FileStamp(mtime.jsonPrimitive.long, size.jsonPrimitive.long, identity.jsonPrimitive.content)
            }
        }
        return Snapshot(visibility, tracks, counts, durations, hours, eventCount, encodedEvents, bridge, fingerprintFiles)
    }

    fun write(connection: Connection, key: Key, snapshot: Snapshot) {
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM canonical_track_totals")
            statement.executeUpdate("DELETE FROM daily_hourly_rollups")
        }
        connection.prepareStatement("INSERT INTO canonical_track_totals VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").use { statement ->
            snapshot.tracks.values.forEachIndexed { index, track ->
                statement.setInt(1, index)
                statement.setString(2, track.id)
                statement.setString(3, track.title)
                statement.setString(4, track.artist)
                statement.setString(5, track.album)
                statement.setString(6, track.albumArtist)
                statement.setLong(7, track.durationMs)
                statement.setString(8, track.path)
                statement.setInt(9, snapshot.playCounts[track.id] ?: 0)
                statement.setLong(10, snapshot.trackDurations[track.id] ?: 0)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        connection.prepareStatement("INSERT INTO daily_hourly_rollups VALUES (?, ?, ?)").use { statement ->
            snapshot.hours.entries.forEachIndexed { index, (date, hours) ->
                val buffer = ByteBuffer.allocate(24 * Long.SIZE_BYTES)
                hours.forEach(buffer::putLong)
                statement.setInt(1, index)
                statement.setLong(2, date.toEpochDay())
                statement.setBytes(3, buffer.array())
                statement.addBatch()
            }
            statement.executeBatch()
        }
        connection.prepareStatement("INSERT OR REPLACE INTO statistics_rollup_snapshot VALUES (1, ?, ?, ?, ?, ?)").use { statement ->
            statement.setString(1, key.identity)
            // Keep the v3 database schema. The rollup key distinguishes the older visibility-only JSON.
            statement.setString(2, buildJsonObject {
                put("visibility", buildJsonObject {
                    snapshot.visibility.forEach { (path, visible) -> put(path, JsonPrimitive(visible)) }
                })
                put("bridgedTrackIds", buildJsonObject {
                    snapshot.bridgedTrackIds.forEach { (event, track) -> put(event, JsonPrimitive(track)) }
                })
                put("fingerprintFiles", buildJsonObject {
                    snapshot.fingerprintFiles.forEach { (path, stamp) ->
                        put(path, if (stamp == null) JsonNull else JsonArray(listOf(JsonPrimitive(stamp.mtimeMs),
                            JsonPrimitive(stamp.size), JsonPrimitive(stamp.identity))))
                    }
                })
            }.toString())
            statement.setInt(3, snapshot.eventCount)
            statement.setBytes(4, snapshot.encodedEvents)
            statement.setBytes(5, digest(snapshot.encodedEvents))
            statement.executeUpdate()
        }
    }

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    // A host reference is valid only with the exact ordered host digest in Key. All
    // exceptions are self-contained so a later undo cannot change an open detail view.
    private class StoredEvents(
        override val size: Int, bytes: ByteArray, base: StatsData
    ) : AbstractList<ListeningEvent>() {
        private val decoded by lazy {
            DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes))).use { input ->
                val source = input.text()
                val tracks = ArrayList<TrackMeta>()
                List(size) {
                    val hostIndex = input.readInt()
                    if (hostIndex >= 0) {
                        val row = base.listens[hostIndex]
                        ListeningEvent(SessionIdentity.hostPrefix(source) + row.id, base.tracks.getValue(row.trackId),
                            listOf(ListeningSpan(row.startTimeMs, row.durationMs)), approximate = true, libraryId = source)
                    } else {
                        val id = input.text()
                        val library = input.text()
                        val trackIndex = input.readInt()
                        if (trackIndex == tracks.size) {
                            tracks.add(TrackMeta(input.text(), input.text(), input.text(), input.text(),
                                input.text(), input.readLong(), input.text()))
                        }
                        val approximate = input.readBoolean()
                        val aliases = List(input.readInt()) { input.text() }.toSet()
                        val spans = input.spans()
                        val precise = if (input.readBoolean()) input.spans() else null
                        val fingerprint = if (input.readBoolean()) input.text() else null
                        ListeningEvent(id, tracks[trackIndex], spans, aliases, approximate, library, precise, fingerprint)
                    }
                }
            }
        }

        override fun get(index: Int): ListeningEvent = decoded[index]
        override fun iterator(): Iterator<ListeningEvent> = decoded.iterator()
    }

    private fun encodeEvents(data: StatsData): ByteArray {
        val history = data.sourceHistory
        val source = if (history == null) "" else DataFiles.sourceId()
        val prefix = SessionIdentity.hostPrefix(source)
        val hostRows = history?.listens.orEmpty()
        val indexes = HashMap<String, Int>()
        hostRows.forEachIndexed { index, row -> indexes[row.id] = index }
        val tracks = HashMap<TrackMeta, Int>()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(bytes)).use { output ->
            output.text(source)
            for (event in data.events) {
                val track = event.track
                if (event.libraryId == source && event.approximate && event.id.startsWith(prefix) &&
                    event.aliases.isEmpty() && event.preciseSpans == null && event.audioFingerprint == null &&
                    track == history?.tracks?.get(track.id)) {
                    val index = indexes[event.id.removePrefix(prefix)]
                    val span = event.spans.singleOrNull()
                    if (index != null && span != null) {
                        val row = hostRows[index]
                        if (row.trackId == track.id && row.startTimeMs == span.startMs && row.durationMs == span.durationMs) {
                            output.writeInt(index)
                            continue
                        }
                    }
                }
                output.writeInt(-1)
                output.text(event.id)
                output.text(event.libraryId)
                val known = tracks[track]
                output.writeInt(known ?: tracks.size)
                if (known == null) {
                    tracks[track] = tracks.size
                    output.text(track.id)
                    output.text(track.title)
                    output.text(track.artist)
                    output.text(track.album)
                    output.text(track.albumArtist)
                    output.writeLong(track.durationMs)
                    output.text(track.path)
                }
                output.writeBoolean(event.approximate)
                output.writeInt(event.aliases.size)
                event.aliases.forEach { output.text(it) }
                output.spans(event.spans)
                output.writeBoolean(event.preciseSpans != null)
                event.preciseSpans?.let { output.spans(it) }
                output.writeBoolean(event.audioFingerprint != null)
                event.audioFingerprint?.let { output.text(it) }
            }
        }
        return bytes.toByteArray()
    }

    private fun DataOutputStream.text(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.text(): String =
        ByteArray(readInt()).also { readFully(it) }.toString(Charsets.UTF_8)

    private fun DataOutputStream.spans(values: List<ListeningSpan>) {
        writeInt(values.size)
        values.forEach { span ->
            writeLong(span.startMs)
            writeLong(span.durationMs)
        }
    }

    private fun DataInputStream.spans(): List<ListeningSpan> =
        List(readInt()) { ListeningSpan(readLong(), readLong()) }
}
