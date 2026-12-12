package com.jethuit.spw.listenstats.data

import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.StringReader
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** v1 totals have no event identity. They remain a separately labelled lower-bound overlay. */
data class LegacyTotals(
    val hours: Map<LocalDate, LongArray> = emptyMap(),
    val tracks: Map<String, TrackMeta> = emptyMap(),
    val counts: Map<String, Int> = emptyMap()
)
data class BackupBundle(
    val events: List<ListeningEvent>,
    val legacy: LegacyTotals = LegacyTotals(),
    val skippedImportRows: Int = 0
) {
    internal val importWarning: String? get() = if (skippedImportRows == 0) null
        else "已跳过 ${skippedImportRows} 条损坏的导入批次记录，原记录已保留"
}

object BackupCodec {
    private const val FORMAT = "spw-listen-stats-backup"
    const val DEFAULT_EXTENSION = ".spwstats.gz"
    private const val MAX_TIME = 253402300799000L
    private const val MAX_SPANS_PER_EVENT = 100_000

    fun isCompressedPath(path: Path): Boolean {
        val name = path.fileName?.toString()?.lowercase().orEmpty()
        return !name.endsWith(".json")
    }

    fun read(path: Path): BackupBundle {
        Files.newInputStream(path).use { raw ->
            return readStream(raw)
        }
    }

    /** Stream-verifies a backup file without materializing every event into a full bundle. */
    fun verify(path: Path) {
        Files.newInputStream(path).use { raw ->
            val stream = maybeDecompress(raw)
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                val firstLine = reader.readLine() ?: throw IllegalArgumentException("备份文件为空")
                val header = runCatching { Json.parseToJsonElement(firstLine).jsonObject }.getOrNull()
                if (header != null && header["format"]?.jsonPrimitive?.contentOrNull == FORMAT &&
                    header["version"]?.jsonPrimitive?.intOrNull == 3) {
                    parseV3Stream(header, reader, collect = false)
                } else {
                    val rest = reader.readText()
                    val full = if (rest.isEmpty()) firstLine else "$firstLine\n$rest"
                    decodeLegacyOrV2(full)
                }
            }
        }
    }

    fun writeAtomic(target: Path, bundle: BackupBundle, compress: Boolean = isCompressedPath(target)) =
        writeCanonical(target, bundle.copy(events = ListeningEvents.union(bundle.events)), compress)

    /** The recorder has already reconciled and clipped these events in a single pass. */
    internal fun writeCanonical(
        target: Path, bundle: BackupBundle, compress: Boolean = isCompressedPath(target),
        beforeReplace: () -> Unit = {}
    ) {
        val absolute = target.toAbsolutePath().normalize()
        absolute.parent?.let { Files.createDirectories(it) }
        val temporary = Files.createTempFile(absolute.parent, ".listen-stats-backup-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { raw ->
                val buffered = BufferedOutputStream(raw, 64 * 1024)
                val out = if (compress) GZIPOutputStream(buffered, 64 * 1024) else buffered
                BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 64 * 1024).use { writer ->
                    writeV3Stream(writer, bundle)
                }
            }
            verify(temporary)
            beforeReplace()
            try {
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun maybeDecompress(raw: InputStream): InputStream {
        val buffered = BufferedInputStream(raw, 64 * 1024)
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == 0x1F && second == 0x8B) GZIPInputStream(buffered, 64 * 1024) else buffered
    }

    /** Consumers must not commit until the footer and GZIP trailer have been verified. */
    internal fun stream(path: Path, accept: (ListeningEvent) -> Unit): LegacyTotals =
        Files.newInputStream(path).use { readStream(it, accept).legacy }

    private fun readStream(raw: InputStream, accept: ((ListeningEvent) -> Unit)? = null): BackupBundle {
        val stream = maybeDecompress(raw)
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            val firstLine = reader.readLine() ?: throw IllegalArgumentException("备份文件为空")
            val header = runCatching { Json.parseToJsonElement(firstLine).jsonObject }.getOrNull()
            if (header != null && header["format"]?.jsonPrimitive?.contentOrNull == FORMAT &&
                header["version"]?.jsonPrimitive?.intOrNull == 3) {
                return parseV3Stream(header, reader, collect = true, accept = accept)!!
            }
            val rest = reader.readText()
            val full = if (rest.isEmpty()) firstLine else "$firstLine\n$rest"
            val bundle = decodeLegacyOrV2(full)
            if (accept != null) bundle.events.forEach(accept)
            return bundle
        }
    }

    private fun writeV3Stream(writer: BufferedWriter, bundle: BackupBundle) {
        val header = buildJsonObject {
            put("format", FORMAT)
            put("version", 3)
            put("exportedAt", Instant.now().toString())
            put("timeZone", ZoneId.systemDefault().id)
        }.toString()
        writer.write(header)
        writer.write('\n'.code)

        val digest = MessageDigest.getInstance("SHA-256")
        fun writeHashedLine(line: String) {
            writer.write(line)
            writer.write('\n'.code)
            digest.update(line.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
        }

        for (event in bundle.events) {
            val line = buildJsonObject {
                put("type", "event")
                put("id", event.id)
                put("library", event.libraryId)
                put("track", trackJson(event.track))
                put("approximate", event.approximate)
                event.audioFingerprint?.takeIf(AudioFingerprint::isSupported)?.let { put("afp", it) }
                put("aliases", buildJsonArray { event.aliases.sorted().forEach { add(JsonPrimitive(it)) } })
                put("spans", buildJsonArray {
                    event.spans.forEach {
                        add(buildJsonArray { add(JsonPrimitive(it.startMs)); add(JsonPrimitive(it.durationMs)) })
                    }
                })
                event.preciseSpans?.let { spans ->
                    put("preciseSpans", buildJsonArray {
                        spans.forEach {
                            add(buildJsonArray { add(JsonPrimitive(it.startMs)); add(JsonPrimitive(it.durationMs)) })
                        }
                    })
                }
            }.toString()
            writeHashedLine(line)
        }

        val sortedHours = bundle.legacy.hours.toSortedMap()
        for ((date, hours) in sortedHours) {
            val line = buildJsonObject {
                put("type", "legacyHour")
                put("date", date.toString())
                put("ms", hours.sum())
                put("hours", buildJsonArray { hours.forEach { add(JsonPrimitive(it)) } })
            }.toString()
            writeHashedLine(line)
        }

        for ((id, track) in bundle.legacy.tracks) {
            val line = buildJsonObject {
                put("type", "legacyTrack")
                put("id", track.id)
                put("title", track.title)
                put("artist", track.artist)
                put("album", track.album)
                put("albumArtist", track.albumArtist)
                put("durationMs", track.durationMs)
                if (track.path.isNotBlank()) put("path", track.path)
                put("count", bundle.legacy.counts[id] ?: 0)
            }.toString()
            writeHashedLine(line)
        }

        val checksum = digest.digest().joinToString("") { "%02x".format(it) }
        val footer = buildJsonObject {
            put("type", "footer")
            put("eventCount", bundle.events.size)
            put("legacyHourCount", sortedHours.size)
            put("legacyTrackCount", bundle.legacy.tracks.size)
            put("checksum", checksum)
        }.toString()
        writer.write(footer)
        writer.write('\n'.code)
    }

    private fun parseV3Stream(
        header: JsonObject, reader: BufferedReader, collect: Boolean,
        accept: ((ListeningEvent) -> Unit)? = null
    ): BackupBundle? {
        require(header["format"]?.jsonPrimitive?.content == FORMAT) { "不是听歌统计备份" }
        require(header["version"]?.jsonPrimitive?.int == 3) { "备份版本不受支持" }

        val digest = MessageDigest.getInstance("SHA-256")
        val ids = HashSet<String>()
        val seenDates = HashSet<LocalDate>()
        val seenLegacyTracks = HashSet<String>()
        val events = if (collect) ArrayList<ListeningEvent>() else null
        val legacyHours = if (collect) linkedMapOf<LocalDate, LongArray>() else null
        val legacyTracks = if (collect) linkedMapOf<String, TrackMeta>() else null
        val legacyCounts = if (collect) linkedMapOf<String, Int>() else null

        var eventCount = 0
        var legacyHourCount = 0
        var legacyTrackCount = 0
        var footer: JsonObject? = null

        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) continue
            require(footer == null) { "备份结尾存在多余数据" }
            val obj = Json.parseToJsonElement(line).jsonObject
            val type = obj["type"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("备份记录缺少类型")
            if (type == "footer") {
                footer = obj
                continue
            }
            digest.update(line.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
            when (type) {
                "event" -> {
                    val parsed = parseEvent(obj, ids, fingerprintField = true)
                    eventCount++
                    if (accept != null) accept(parsed) else events?.add(parsed)
                }
                "legacyHour" -> {
                    val (date, array) = parseLegacyHourRow(obj, seenDates)
                    legacyHourCount++
                    legacyHours?.put(date, array)
                }
                "legacyTrack" -> {
                    val (track, count) = parseLegacyTrackRow(obj, seenLegacyTracks)
                    legacyTrackCount++
                    legacyTracks?.put(track.id, track)
                    legacyCounts?.put(track.id, count)
                }
                else -> throw IllegalArgumentException("不支持的备份记录类型：$type")
            }
        }

        val end = footer ?: throw IllegalArgumentException("备份不完整，缺少校验尾")
        val expectedChecksum = end["checksum"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("备份缺少校验和")
        val actualChecksum = digest.digest().joinToString("") { "%02x".format(it) }
        require(expectedChecksum == actualChecksum) { "备份校验失败" }
        require(end["eventCount"]?.jsonPrimitive?.int == eventCount) { "备份会话数量校验失败" }
        require(end["legacyHourCount"]?.jsonPrimitive?.int == legacyHourCount) { "备份旧版日期数量校验失败" }
        require(end["legacyTrackCount"]?.jsonPrimitive?.int == legacyTrackCount) { "备份旧版歌曲数量校验失败" }

        return if (collect) {
            BackupBundle(events!!, LegacyTotals(legacyHours!!, legacyTracks!!, legacyCounts!!))
        } else null
    }

    fun decode(text: String): BackupBundle {
        val trimmed = text.trimStart()
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline > 0) {
            val firstLine = trimmed.substring(0, firstNewline).trimEnd('\r')
            val header = runCatching { Json.parseToJsonElement(firstLine).jsonObject }.getOrNull()
            if (header != null && header["format"]?.jsonPrimitive?.contentOrNull == FORMAT &&
                header["version"]?.jsonPrimitive?.intOrNull == 3) {
                BufferedReader(StringReader(trimmed)).use { reader ->
                    reader.readLine() // consume header
                    return parseV3Stream(header, reader, collect = true)!!
                }
            }
        }
        return decodeLegacyOrV2(text)
    }

    private fun decodeLegacyOrV2(text: String): BackupBundle {
        val root = Json.parseToJsonElement(text).jsonObject
        require(root["format"]?.jsonPrimitive?.content == FORMAT) { "不是听歌统计备份" }
        val version = root["version"]!!.jsonPrimitive.int
        val expected = root["checksum"]?.jsonPrimitive?.content
        require(expected != null) { "备份缺少校验和" }
        if (version == 1) {
            val records = root["records"]!!.jsonArray
            val tracks = root["tracks"]!!.jsonArray
            require(expected == hash("$records\n$tracks")) { "备份校验失败" }
            return BackupBundle(emptyList(), parseLegacy(records, tracks))
        }
        require(version == 2) { "备份版本不受支持" }
        val payload = root["payload"]!!.jsonObject
        require(expected == hash(payload.toString())) { "备份校验失败" }
        val events = payload["events"]!!.jsonArray
        val ids = hashSetOf<String>()
        val parsed = events.map { element -> parseEvent(element.jsonObject, ids) }
        val legacy = payload["legacy"]!!.jsonObject
        return BackupBundle(parsed, parseLegacy(legacy["records"]!!.jsonArray, legacy["tracks"]!!.jsonArray))
    }

    internal fun parseSpans(array: JsonArray, allowClockCorrection: Boolean = false): List<ListeningSpan> {
        require(array.size <= MAX_SPANS_PER_EVENT) { "单次会话片段过多" }
        val spans = array.map {
            val pair = it.jsonArray
            require(pair.size == 2)
            val start = pair[0].jsonPrimitive.long
            val duration = pair[1].jsonPrimitive.long
            ListeningSpan(start, duration)
        }
        validateSpans(spans, allowClockCorrection)
        return spans
    }

    internal fun validateSpans(spans: List<ListeningSpan>, allowClockCorrection: Boolean = false) {
        require(spans.size <= MAX_SPANS_PER_EVENT)
        var end = 0L
        for (span in spans) {
            val start = if (allowClockCorrection) maxOf(end, span.startMs) else span.startMs
            require(span.startMs >= 0 && span.durationMs in 1..604_800_000L && start in end..MAX_TIME - span.durationMs) {
                "收听片段时间不合法、重叠或顺序错误"
            }
            end = start + span.durationMs
        }
    }

    internal fun parseAliases(array: JsonArray): Set<String> = array.map { it.jsonPrimitive.content }.toSet().also { aliases ->
        require(aliases.size <= 100 && aliases.all { it.isNotBlank() && it.length <= 500 })
    }

    private fun parseEvent(obj: JsonObject, ids: MutableSet<String>, fingerprintField: Boolean = false): ListeningEvent {
        val id = obj.string("id")
        require(id.isNotBlank() && ids.add(id)) { "会话 ID 重复或为空" }
        val library = obj.string("library")
        java.util.UUID.fromString(library)
        val track = parseTrack(obj["track"]!!.jsonObject)
        val spans = parseSpans(obj["spans"]!!.jsonArray)
        val precise = obj["preciseSpans"]?.jsonArray?.let { parseSpans(it) }
        val aliases = parseAliases(obj["aliases"]!!.jsonArray)
        val fingerprint = if (fingerprintField) {
            (obj["afp"] as? JsonPrimitive)?.contentOrNull?.takeIf(AudioFingerprint::isSupported)
        } else null
        return ListeningEvent(id, track, spans, aliases, obj["approximate"]!!.jsonPrimitive.boolean, library, precise,
            audioFingerprint = fingerprint)
    }

    fun encode(bundle: BackupBundle): String {
        val payload = buildJsonObject {
            put("events", buildJsonArray { ListeningEvents.union(bundle.events).forEach { event ->
                add(buildJsonObject {
                    put("id", event.id); put("library", event.libraryId)
                    put("track", trackJson(event.track)); put("approximate", event.approximate)
                    put("aliases", buildJsonArray { event.aliases.sorted().forEach { add(JsonPrimitive(it)) } })
                    put("spans", buildJsonArray { event.spans.forEach {
                        add(buildJsonArray { add(JsonPrimitive(it.startMs)); add(JsonPrimitive(it.durationMs)) })
                    } })
                    event.preciseSpans?.let { spans ->
                        put("preciseSpans", buildJsonArray { spans.forEach {
                            add(buildJsonArray { add(JsonPrimitive(it.startMs)); add(JsonPrimitive(it.durationMs)) })
                        } })
                    }
                })
            } })
            put("legacy", buildJsonObject {
                put("records", buildJsonArray { bundle.legacy.hours.toSortedMap().forEach { (date, hours) ->
                    add(buildJsonObject {
                        put("date", date.toString()); put("ms", hours.sum())
                        put("hours", buildJsonArray { hours.forEach { add(JsonPrimitive(it)) } })
                    })
                } })
                put("tracks", buildJsonArray { bundle.legacy.tracks.forEach { (id, track) ->
                    add(JsonObject(trackJson(track) + ("count" to JsonPrimitive(bundle.legacy.counts[id] ?: 0))))
                } })
            })
        }
        return buildJsonObject {
            put("format", FORMAT); put("version", 2)
            put("exportedAt", Instant.now().toString()); put("timeZone", ZoneId.systemDefault().id)
            put("payload", payload); put("checksum", hash(payload.toString()))
        }.toString()
    }

    fun union(left: BackupBundle, right: BackupBundle) = BackupBundle(
        ListeningEvents.union(left.events + right.events), mergeLegacy(left.legacy, right.legacy))

    fun apply(data: StatsData, bundle: BackupBundle): StatsData {
        val merged = if (bundle.events.isEmpty()) data
            else ListeningEvents.aggregate(data, data.events + LiveStore.correctImportedEvents(bundle.events))
        return applyLegacy(merged, bundle.legacy)
    }

    /** Apply the v1 lower bound only after the exact/host event union is aggregated. */
    fun applyLegacy(merged: StatsData, legacy: LegacyTotals): StatsData {
        if (legacy.hours.isEmpty() && legacy.tracks.isEmpty() && legacy.counts.isEmpty()) return merged
        val base = LegacyTotals(merged.hourlyMillis, merged.tracks, merged.playCounts)
        val totals = mergeLegacy(base, legacy)
        return merged.copy(hourlyMillis = totals.hours, dailyMillis = totals.hours.mapValues { it.value.sum() },
            tracks = totals.tracks, playCounts = totals.counts)
    }

    internal fun updateLegacy(
        current: StatsData, previous: StatsData, legacy: LegacyTotals,
        changed: Set<String>, days: Set<LocalDate>
    ): StatsData {
        if (legacy.hours.isEmpty() && legacy.tracks.isEmpty() && legacy.counts.isEmpty()) return current
        fun <K, V : Any> Map<K, V>.select(keys: Set<K>) =
            keys.mapNotNull { key -> get(key)?.let { key to it } }.toMap()
        val affected = mergeLegacy(
            LegacyTotals(current.hourlyMillis.select(days), current.tracks.select(changed), current.playCounts.select(changed)),
            LegacyTotals(legacy.hours.select(days), legacy.tracks.select(changed), legacy.counts.select(changed))
        )
        return current.copy(
            hourlyMillis = previous.hourlyMillis.updated(days.associateWith { affected.hours[it] }),
            dailyMillis = previous.dailyMillis.updated(days.associateWith { affected.hours[it]?.sum() }),
            tracks = previous.tracks.updated(changed.associateWith { affected.tracks[it] }),
            playCounts = previous.playCounts.updated(changed.associateWith { affected.counts[it] })
        )
    }

    private fun mergeLegacy(a: LegacyTotals, b: LegacyTotals): LegacyTotals {
        val hours = a.hours.mapValues { it.value.copyOf() }.toMutableMap()
        b.hours.forEach { (date, incoming) ->
            val target = hours.getOrPut(date) { LongArray(24) }
            for (i in 0..23) target[i] = maxOf(target[i], incoming[i])
        }
        val tracks = b.tracks.toMutableMap()
        a.tracks.forEach { (id, track) ->
            tracks[id] = tracks[id]?.let { ListeningEvents.mergeTrack(track, it) } ?: track
        }
        val counts = a.counts.toMutableMap()
        b.counts.forEach { (id, count) -> counts[id] = maxOf(counts[id] ?: 0, count) }
        return LegacyTotals(hours, tracks, counts)
    }

    private fun parseLegacyHourRow(obj: JsonObject, seenDates: MutableSet<LocalDate>): Pair<LocalDate, LongArray> {
        val date = LocalDate.parse(obj.string("date"))
        require(date.year in 1970..9999 && seenDates.add(date)) { "日期重复或无效" }
        val values = obj["hours"]!!.jsonArray
        require(values.size == 24) { "小时数据必须为 24 项" }
        val array = values.map { it.jsonPrimitive.long }.toLongArray()
        require(array.all { it in 0..86_400_000L }) { "小时数据不能为负或溢出" }
        require(array.sum() == obj["ms"]!!.jsonPrimitive.long) { "每日与小时数据不一致" }
        return date to array
    }

    private fun parseLegacyTrackRow(obj: JsonObject, seenIds: MutableSet<String>): Pair<TrackMeta, Int> {
        val track = parseTrack(obj)
        require(seenIds.add(track.id)) { "歌曲 ID 重复" }
        val count = obj["count"]!!.jsonPrimitive.int
        require(count >= 0) { "播放次数不能为负" }
        return track to count
    }

    private fun parseLegacy(records: JsonArray, tracks: JsonArray): LegacyTotals {
        val seenDates = hashSetOf<LocalDate>()
        val hours = linkedMapOf<LocalDate, LongArray>()
        records.forEach { element ->
            val (date, array) = parseLegacyHourRow(element.jsonObject, seenDates)
            hours[date] = array
        }
        val seenIds = hashSetOf<String>()
        val metas = linkedMapOf<String, TrackMeta>()
        val counts = linkedMapOf<String, Int>()
        tracks.forEach { element ->
            val (track, count) = parseLegacyTrackRow(element.jsonObject, seenIds)
            metas[track.id] = track; counts[track.id] = count
        }
        return LegacyTotals(hours, metas, counts)
    }

    private fun trackJson(track: TrackMeta) = buildJsonObject {
        put("id", track.id); put("title", track.title); put("artist", track.artist)
        put("album", track.album); put("albumArtist", track.albumArtist); put("durationMs", track.durationMs)
        if (track.path.isNotBlank()) put("path", track.path)
    }
    internal fun validTrack(track: TrackMeta): Boolean =
        track.id.isNotBlank() && track.durationMs in 0..604_800_000L &&
            listOf(track.id, track.title, track.artist, track.album, track.path).all { it.length <= 16_384 }

    private fun parseTrack(obj: JsonObject): TrackMeta {
        val id = obj.string("id")
        val duration = obj["durationMs"]!!.jsonPrimitive.long
        val path = obj["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return TrackMeta(id, obj.string("title"), obj.string("artist"), obj.string("album"),
            obj["albumArtist"]?.jsonPrimitive?.contentOrNull.orEmpty(), duration, path).also {
            require(validTrack(it)) { "歌曲信息不合法" }
        }
    }
    private fun JsonObject.string(key: String) = this[key]!!.jsonPrimitive.content.also {
        require(it.length <= 16_384) { "文本字段过长" }
    }
    fun hash(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
