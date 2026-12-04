import com.jethuit.spw.listenstats.data.AudioFingerprint
import com.jethuit.spw.listenstats.data.BackupBundle
import com.jethuit.spw.listenstats.data.BackupCodec
import com.jethuit.spw.listenstats.data.ListeningEvent
import com.jethuit.spw.listenstats.data.ListeningSpan
import com.jethuit.spw.listenstats.data.LiveSession
import com.jethuit.spw.listenstats.data.LocalStatsDb
import com.jethuit.spw.listenstats.data.StatisticsRollups
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.TrackMeta
import com.jethuit.spw.listenstats.data.TrackVisibility
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

// Synthetic containers only: no real audio library, history or host files are read.
fun main(args: Array<String>) {
    val work = Path.of(args.firstOrNull() ?: "build/tests-fingerprint/work").toAbsolutePath()
    checkAudioFingerprint(work)
    checkFingerprintBridge(work.resolve("bridge"))
}

fun checkAudioFingerprint(work: Path) {
    Files.createDirectories(work)
    var passed = 0
    fun test(name: String, body: () -> Unit) { body(); passed++; println("PASS $name") }
    var fileCounter = 0
    fun write(folder: String, extension: String, bytes: ByteArray): Path {
        val directory = Files.createDirectories(work.resolve(folder))
        return directory.resolve("song-${fileCounter++}.$extension").also { Files.write(it, bytes) }
    }
    fun fingerprint(path: Path): String =
        checkNotNull(AudioFingerprint.compute(path)) { "No fingerprint for $path" }

    val studio = mpegAudio(seed = 1, size = 300_000)
    val live = mpegAudio(seed = 2, size = 300_000)

    test("fingerprint format carries the algorithm version prefix") {
        val value = fingerprint(write("a", "mp3", studio))
        check(AudioFingerprint.isSupported(value) && value.startsWith("afp1:")) { value }
        check(!AudioFingerprint.isSupported(value.replace("afp1:", "afp9:")))
        check(!AudioFingerprint.isSupported("afp1:" + "g".repeat(32)))
    }
    test("MP3 keeps its fingerprint across paths, ID3v2 edits, covers, APEv2 and ID3v1") {
        val plain = write("C-drive", "mp3", studio)
        val tagged = write("D-drive/Music", "mp3", concat(
            id3v2(frame("TIT2", "Studio".toByteArray())), studio, id3v1("Studio")))
        val retagged = write("E-drive/Other", "mp3", concat(
            id3v2(frame("TIT2", "Renamed title".toByteArray()), frame("APIC", Random(9).nextBytes(70_000))),
            id3v2(frame("TPE1", "Second tag".toByteArray()), withFooter = true),
            studio, apeTag(withHeader = true), id3v1("Another title")))
        check(fingerprint(plain) == fingerprint(tagged) && fingerprint(tagged) == fingerprint(retagged))
        val payload = checkNotNull(AudioFingerprint.locatePayload(retagged))
        check(payload.format == AudioFingerprint.Format.MPEG && payload.length == studio.size.toLong())
    }
    test("different audio content and changes in each sampled region change the fingerprint") {
        val original = fingerprint(write("diff", "mp3", studio))
        check(fingerprint(write("diff", "mp3", live)) != original)
        for (offset in listOf(100, studio.size / 2, studio.size - 100)) {
            val edited = studio.copyOf().also { it[offset] = (it[offset] + 1).toByte() }
            check(fingerprint(write("diff", "mp3", edited)) != original) { "Edit at $offset was not detected" }
        }
        check(fingerprint(write("diff", "mp3", studio.copyOf(studio.size - 1))) != original)
    }
    test("FLAC ignores metadata block edits, pictures, padding and a prepended ID3v2 tag") {
        val frames = flacFrames(seed = 3, size = 400_000)
        val first = write("flac", "flac", flac(frames,
            flacBlock(4, "vendor ARTIST=Old".toByteArray()), flacBlock(6, Random(4).nextBytes(20_000))))
        val second = write("flac/moved", "flac", flac(frames,
            flacBlock(4, "vendor ARTIST=New TITLE=Changed".toByteArray()), flacBlock(6, Random(5).nextBytes(90_000)),
            flacBlock(1, ByteArray(8_192))))
        val prefixed = write("flac", "flac", concat(id3v2(frame("TIT2", "x".toByteArray())),
            flac(frames, flacBlock(4, "vendor".toByteArray()))))
        check(fingerprint(first) == fingerprint(second) && fingerprint(second) == fingerprint(prefixed))
        check(checkNotNull(AudioFingerprint.locatePayload(second)).length == frames.size.toLong())
        val edited = frames.copyOf().also { it[frames.size / 2] = (it[frames.size / 2] + 1).toByte() }
        check(fingerprint(write("flac", "flac", flac(edited, flacBlock(4, "vendor".toByteArray())))) != fingerprint(first))
    }
    test("M4A ignores moov/meta/cover edits, free boxes, box order and 64-bit mdat headers") {
        val samples = Random(6).nextBytes(500_000)
        val first = write("m4a", "m4a", concat(ftyp(), box("moov", box("udta", box("meta",
            "title=Old".toByteArray(), box("covr", Random(7).nextBytes(30_000))))), box("mdat", samples)))
        val second = write("m4a/moved", "m4a", concat(ftyp(), box("free", ByteArray(4_000)), largeBox("mdat", samples),
            box("moov", box("udta", box("meta", "title=New and longer".toByteArray(),
                box("covr", Random(8).nextBytes(120_000)))))))
        check(fingerprint(first) == fingerprint(second))
        val payload = checkNotNull(AudioFingerprint.locatePayload(second))
        check(payload.format == AudioFingerprint.Format.MP4 && payload.length == samples.size.toLong())
        val edited = samples.copyOf().also { it[10] = (it[10] + 1).toByte() }
        check(fingerprint(write("m4a", "m4a", concat(ftyp(), box("mdat", edited), box("moov", ByteArray(16))))) !=
            fingerprint(first))
    }
    test("small payloads are hashed completely") {
        val small = mpegAudio(seed = 10, size = 1_000)
        val original = fingerprint(write("small", "mp3", concat(id3v2(frame("TIT2", "a".toByteArray())), small)))
        check(original == fingerprint(write("small/moved", "mp3", concat(small, id3v1("b")))))
        val edited = small.copyOf().also { it[500] = (it[500] + 1).toByte() }
        check(fingerprint(write("small", "mp3", edited)) != original)
    }
    test("unknown formats fall back to whole-file sampling without failing") {
        val wav = concat("RIFF".toByteArray(), ByteArray(4), "WAVEfmt ".toByteArray(), Random(11).nextBytes(100_000))
        val first = write("wav", "wav", wav)
        val payload = checkNotNull(AudioFingerprint.locatePayload(first))
        check(payload.format == AudioFingerprint.Format.OTHER && payload.start == 0L && payload.length == wav.size.toLong())
        check(fingerprint(first) == fingerprint(write("wav/moved", "wav", wav)))
    }
    test("optional fingerprints survive v3 backups, SQLite and the persisted rollup") {
        val media = write("stored", "mp3", studio)
        val value = fingerprint(media)
        val source = "64f3d332-cf81-412f-a832-dfcee68b895d"
        val track = TrackMeta("song", "Synthetic song", "", "", "", 200_999, media.toString())
        val span = ListeningSpan(1_000, 2_000)
        val event = ListeningEvent("saved", track, listOf(span), libraryId = source, audioFingerprint = value)
        val without = event.copy(id = "older", spans = listOf(ListeningSpan(5_000, 1_000)), audioFingerprint = null)
        val directory = Files.createTempDirectory(work, "storage-")
        val backup = directory.resolve("stats.spwstats.gz")
        val bundle = BackupBundle(listOf(event, without))
        BackupCodec.writeAtomic(backup, bundle)
        val decoded = BackupCodec.read(backup)
        check(decoded.events.associate { it.id to it.audioFingerprint } == mapOf("saved" to value, "older" to null))
        check(BackupCodec.decode(BackupCodec.encode(bundle)).events.all { it.audioFingerprint == null })

        try {
            val session = LiveSession("session", track.id, span.startMs, span.durationMs, track.title, "", "", "",
                track.durationMs, finalized = true, spans = mutableListOf(span), path = track.path,
                audioFingerprint = value)
            LocalStatsDb.upsertLiveSessions(directory, source, listOf(0 to session))
            LocalStatsDb.appendImportBatch(directory, backup.fileName.toString(), decoded.events, decoded.legacy)
            LocalStatsDb.close()
            check(LocalStatsDb.readLiveSessions(directory, LocalStatsDb.LiveRows.All).single().session == session)
            check(LocalStatsDb.readAllImported(directory).events.toSet() == decoded.events.toSet())

            val expectedPath = media.toAbsolutePath().normalize().toString()
            val alternate = media.parent.resolve("sub").resolve("..").resolve(media.fileName).toString()
            val stamp = LocalStatsDb.TrackFingerprint(alternate, 10, Files.size(media), value, "file-1")
            LocalStatsDb.upsertTrackFingerprints(directory, listOf(stamp))
            check(LocalStatsDb.readTrackFingerprints(directory) == mapOf(expectedPath to stamp.copy(path = expectedPath)))
            val newer = stamp.copy(path = expectedPath, mtimeMs = 20, size = stamp.size + 1, fileIdentity = "file-2")
            LocalStatsDb.upsertTrackFingerprints(directory, listOf(newer))
            check(LocalStatsDb.readTrackFingerprints(directory) == mapOf(expectedPath to newer))

            val key = StatisticsRollups.Key("host", checkNotNull(LocalStatsDb.rollupEpoch(directory)), source, "UTC", 0)
            val base = StatsData.empty(databaseFound = true)
            val snapshot = StatisticsRollups.capture(base.copy(events = decoded.events), TrackVisibility.Snapshot())
            LocalStatsDb.writeRollup(directory, key, snapshot)
            val persisted = checkNotNull(LocalStatsDb.readRollup(directory, key)).first
            check(persisted.restore(base, TrackVisibility.Snapshot()).events == decoded.events)
            check(LocalStatsDb.readRollup(directory, key.copy(fingerprintToken = "different index")) == null)
        } finally {
            LocalStatsDb.close()
        }
    }
    test("missing, directory, empty and structurally broken files return null") {
        check(AudioFingerprint.compute(work.resolve("missing.mp3")) == null)
        check(AudioFingerprint.compute(work) == null)
        check(AudioFingerprint.compute(write("broken", "mp3", ByteArray(0))) == null)
        val overrunFlac = concat("fLaC".toByteArray(), byteArrayOf(0x84.toByte(), 0x7F, 0, 0), ByteArray(100))
        check(AudioFingerprint.compute(write("broken", "flac", overrunFlac)) == null)
        val overrunBox = concat(ftyp(), ByteBuffer.allocate(8).putInt(1_000_000).put("mdat".toByteArray()).array(), ByteArray(64))
        check(AudioFingerprint.compute(write("broken", "m4a", overrunBox)) == null)
        // Synchsafe size bytes must keep their high bit clear.
        val badId3 = concat("ID3".toByteArray(), byteArrayOf(4, 0, 0, 0, 0, 0x80.toByte(), 0), studio)
        check(AudioFingerprint.compute(write("broken", "mp3", badId3)) == null)
    }
    println("$passed audio fingerprint cases passed")
}

private fun concat(vararg parts: ByteArray): ByteArray =
    ByteArrayOutputStream().also { output -> parts.forEach { output.write(it) } }.toByteArray()

private fun mpegAudio(seed: Int, size: Int): ByteArray =
    Random(seed).nextBytes(size).also { it[0] = 0xFF.toByte(); it[1] = 0xFB.toByte() }

private fun synchsafe(value: Int): ByteArray =
    byteArrayOf((value shr 21 and 0x7F).toByte(), (value shr 14 and 0x7F).toByte(),
        (value shr 7 and 0x7F).toByte(), (value and 0x7F).toByte())

private fun frame(id: String, body: ByteArray): ByteArray =
    concat(id.toByteArray(), synchsafe(body.size), ByteArray(2), body)

private fun id3v2(vararg frames: ByteArray, withFooter: Boolean = false): ByteArray {
    val body = concat(*frames, ByteArray(256)) // Trailing padding counts towards the declared size.
    val flags = if (withFooter) 0x10 else 0
    val header = concat("ID3".toByteArray(), byteArrayOf(4, 0, flags.toByte()), synchsafe(body.size))
    val footer = if (withFooter) concat("3DI".toByteArray(), byteArrayOf(4, 0, flags.toByte()), synchsafe(body.size)) else ByteArray(0)
    return concat(header, body, footer)
}

private fun id3v1(title: String): ByteArray =
    ByteArray(128).also { tag -> "TAG$title".toByteArray().copyInto(tag, endIndex = minOf(33, 3 + title.length)) }

private fun apeTag(withHeader: Boolean): ByteArray {
    val items = "Title=APE value with cover".toByteArray()
    fun headerOrFooter(isHeader: Boolean): ByteArray = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        .put("APETAGEX".toByteArray()).putInt(2000).putInt(items.size + 32).putInt(1)
        .putInt((if (withHeader) 0x8000_0000.toInt() else 0) or (if (isHeader) 0x2000_0000 else 0)).put(ByteArray(8)).array()
    return concat(if (withHeader) headerOrFooter(true) else ByteArray(0), items, headerOrFooter(false))
}

private fun flacFrames(seed: Int, size: Int): ByteArray =
    Random(seed).nextBytes(size).also { it[0] = 0xFF.toByte(); it[1] = 0xF8.toByte() }

private fun flacBlock(type: Int, body: ByteArray): Pair<Int, ByteArray> = type to body

/** STREAMINFO always comes first; the final block carries the last-block flag. */
private fun flac(frames: ByteArray, vararg blocks: Pair<Int, ByteArray>): ByteArray {
    val all = listOf(0 to ByteArray(34)) + blocks
    val metadata = all.mapIndexed { index, (type, body) ->
        val last = if (index == all.lastIndex) 0x80 else 0
        concat(byteArrayOf((last or type).toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()), body)
    }
    return concat("fLaC".toByteArray(), *metadata.toTypedArray(), frames)
}

private fun box(type: String, vararg body: ByteArray): ByteArray {
    val content = concat(*body)
    return concat(ByteBuffer.allocate(8).putInt(8 + content.size).put(type.toByteArray()).array(), content)
}

private fun largeBox(type: String, body: ByteArray): ByteArray =
    concat(ByteBuffer.allocate(16).putInt(1).put(type.toByteArray()).putLong(16L + body.size).array(), body)

private fun ftyp(): ByteArray = box("ftyp", "M4A ".toByteArray(), ByteArray(4), "M4A mp42isom".toByteArray())
