package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext

/** One enable session samples the local library on a single background coroutine. */
internal class TrackFingerprintIndex(
    private val scope: CoroutineScope,
    private val storageLock: Lock = ReentrantLock(),
    private val waitForNextScan: suspend (Long) -> Unit = { delay(it) }
) {
    private var scanner: Job? = null
    @Volatile private var permitted: (() -> Boolean)? = null
    @Volatile private var published: Snapshot? = null

    /** Access from the statistics IO path. Previously used files are verified on every read. */
    val current: Snapshot?
        get() = snapshotForRecording()?.takeIf { it.filesUnchanged() }

    /** Recording validates its own source path and does not depend on prior lookups. */
    fun snapshotForRecording(): Snapshot? =
        published?.takeIf { scope.isActive && permitted?.invoke() == true }

    /** Seed the first statistics read from validated SQLite entries and file metadata alone. */
    suspend fun prepareCached(hostPath: () -> Path?, allowed: () -> Boolean) = withContext(Dispatchers.IO) {
        permitted = allowed
        if (!allowed()) return@withContext
        val path = hostPath() ?: return@withContext
        val snapshot = try {
            scan(path, DataFiles.directory(), allowed, cachedOnly = true, coroutineContext)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PluginLog.error("reading startup audio fingerprint cache failed", failure)
            null
        }
        ensureActive()
        if (allowed() && hostPath() == path) published = snapshot
    }

    @Synchronized fun start(hostPath: () -> Path?, allowed: () -> Boolean) {
        if (scanner != null || !scope.isActive) return
        val directory = DataFiles.directory()
        permitted = allowed
        scanner = scope.launch(Dispatchers.IO) {
            var warned = false
            var stableRounds = 0
            try {
                while (isActive) {
                    val path = if (allowed()) hostPath() else null
                    val next = try {
                        path?.let { scan(it, directory, allowed, cachedOnly = false, coroutineContext, published) }
                            .also { warned = false }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (!warned) PluginLog.error("reading audio fingerprint catalog failed", failure)
                        warned = true
                        null
                    }
                    ensureActive()
                    val retained = published?.takeIf { !it.cachedOnly && it.token == next?.token && it.filesUnchanged() }
                    published = if (allowed() && hostPath() == path) retained ?: next else null
                    stableRounds = if (retained != null && published === retained) {
                        (stableRounds + 1).coerceAtMost(SCAN_INTERVALS_MS.lastIndex)
                    } else 0
                    waitForNextScan(SCAN_INTERVALS_MS[stableRounds])
                }
            } finally {
                published = null
            }
        }
    }

    /** Deterministic scanner entry for isolated diagnostics and tests. */
    internal suspend fun scan(hostPath: Path): Snapshot? = withContext(Dispatchers.IO) {
        scan(hostPath, DataFiles.directory(), allowed = { true }, cachedOnly = false, coroutineContext)
    }

    private fun scan(
        hostPath: Path,
        directory: Path,
        allowed: () -> Boolean,
        cachedOnly: Boolean,
        operation: CoroutineContext,
        previous: Snapshot? = null
    ): Snapshot? {
        val stored = storageLock.withLock {
            operation.ensureActive()
            if (!allowed()) return null
            runCatching { LocalStatsDb.readTrackFingerprints(directory) }
                .onFailure { PluginLog.error("reading cached audio fingerprints failed", it) }
                .getOrDefault(emptyMap())
        }
        if (cachedOnly && stored.isEmpty()) return null
        val reader = storageLock.withLock {
            operation.ensureActive()
            if (!allowed()) return null
            HostDatabase.TrackCatalogReader(hostPath)
        }
        reader.use {
            val catalog = reader.read() ?: reader.read() ?: return null
            val sameCatalog = previous?.hasCatalog(reader.identityToken, catalog.tracks) == true
            if (previous != null && !sameCatalog) published = null
            val trackPaths = HashMap<String, Path>()
            val files = LinkedHashMap<Path, FileReading>()
            val updates = ArrayList<LocalStatsDb.TrackFingerprint>()
            var pending = false
            for ((index, track) in catalog.tracks.values.withIndex()) {
                operation.ensureActive()
                if (index % PERMISSION_CHECK_INTERVAL == 0 && !allowed()) return null
                val path = localPath(track.path) ?: continue
                trackPaths[track.id] = path
                if (files.containsKey(path)) continue

                val stamp = fileStamp(path)
                val cachedFingerprint = stored[path.toString()].matchingFingerprint(stamp)
                val reading = if (cachedOnly || cachedFingerprint != null) {
                    if (stamp != null && cachedFingerprint == null) pending = true
                    FileReading(stamp, cachedFingerprint)
                } else sample(path, stamp)
                if (!cachedOnly && cachedFingerprint == null && stamp != null && stamp != fileStamp(path)) return null
                files[path] = reading
                val fingerprint = reading.fingerprint
                if (previous != null && sameCatalog && !previous.cachedOnly && !previous.hasFile(path, reading)) published = null
                if (!cachedOnly && stamp != null && cachedFingerprint == null && fingerprint != null) {
                    updates += LocalStatsDb.TrackFingerprint(path.toString(), stamp.mtimeMs, stamp.size, fingerprint, stamp.identity)
                    if (updates.size == WRITE_BATCH_SIZE && !persist(operation, allowed, directory, updates)) return null
                }
            }
            if (!reader.stillMatches(catalog) || !persist(operation, allowed, directory, updates)) return null
            return Snapshot(reader.identityToken, catalog.tracks, trackPaths, files,
                cachedOnly, complete = !pending, stored = if (cachedOnly) stored else emptyMap())
        }
    }

    private fun persist(
        operation: CoroutineContext,
        allowed: () -> Boolean,
        directory: Path,
        updates: MutableList<LocalStatsDb.TrackFingerprint>
    ): Boolean = storageLock.withLock {
        operation.ensureActive()
        if (!allowed()) return false
        if (updates.isNotEmpty()) {
            runCatching { LocalStatsDb.upsertTrackFingerprints(directory, updates) }
                .onFailure { PluginLog.error("saving audio fingerprint cache failed", it) }
            updates.clear()
        }
        true
    }

    internal class Snapshot(
        private val hostIdentity: String,
        private val tracks: Map<String, TrackMeta>,
        private val trackPaths: Map<String, Path>,
        private val files: Map<Path, FileReading>,
        internal val cachedOnly: Boolean,
        val complete: Boolean,
        private val stored: Map<String, LocalStatsDb.TrackFingerprint>
    ) {
        val catalogIds: Set<String> = tracks.keys
        val token: String = token(hostIdentity, tracks, files)
        private val byFingerprint = tracks.values.mapNotNull { track ->
            trackPaths[track.id]?.let(files::get)?.fingerprint?.let { it to track }
        }.groupBy({ it.first }, { it.second })

        private val observed = ConcurrentHashMap<Path, FileReading>()
        private val retained = ConcurrentHashMap<Path, FileReading>()

        internal fun hasCatalog(identity: String, catalog: Map<String, TrackMeta>): Boolean =
            hostIdentity == identity && tracks == catalog

        internal fun hasFile(path: Path, reading: FileReading): Boolean = files[path] == reading

        /** Include every indexed candidate before validating a preferred or unique candidate. */
        fun candidates(hash: String): List<TrackMeta> = if (complete) byFingerprint[hash].orEmpty() else emptyList()

        fun fingerprint(track: TrackMeta, evidence: FileEvidence? = null): String? {
            val path = trackPaths[track.id] ?: return null
            if (localPath(track.path) != path) return null
            val reading = files[path] ?: return null
            observed.putIfAbsent(path, reading)
            evidence?.observe(path, reading.stamp)
            return reading.fingerprint.takeIf { reading.stamp == fileStamp(path) }
        }

        /** Only historical local audio files without a stored fingerprint need this slow path. */
        fun fingerprintByRetainedPath(track: TrackMeta, evidence: FileEvidence): String? {
            val path = localPath(track.path) ?: return null
            val extension = path.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (extension !in retainedAudioExtensions) return null
            val stamp = fileStamp(path)
            evidence.observe(path, stamp)
            if (stamp == null) return null
            val cached = files[path]?.takeIf { it.fingerprint != null } ?: retained[path]
            cached?.takeIf { it.stamp == stamp }?.let { return it.fingerprint }
            if (cachedOnly) {
                return stored[path.toString()].matchingFingerprint(stamp) ?: run {
                    evidence.awaitingSample = true
                    null
                }
            }
            val reading = sample(path, stamp).also {
                if (it.fingerprint != null) retained[path] = it
            }
            return reading.fingerprint.takeIf { reading.stamp == fileStamp(path) }
        }

        fun filesUnchanged(): Boolean = observed.all { (path, reading) -> fileStamp(path) == reading.stamp }
    }

    internal data class FileReading(val stamp: FileStamp?, val fingerprint: String?)
    internal data class FileStamp(val mtimeMs: Long, val size: Long, val identity: String)

    internal class FileEvidence {
        private val stamps = LinkedHashMap<String, FileStamp?>()
        var awaitingSample = false
        var stable = true
            private set

        fun observe(path: Path, stamp: FileStamp?) {
            val key = path.toString()
            if (stamps.containsKey(key) && stamps[key] != stamp) stable = false
            stamps[key] = stamp
        }

        fun checkedFiles(): Map<String, FileStamp?> = stamps.toMap()
    }

    companion object {
        private val SCAN_INTERVALS_MS = longArrayOf(30_000, 30_000, 60_000, 120_000, 240_000, 300_000)
        private const val WRITE_BATCH_SIZE = 128
        private const val PERMISSION_CHECK_INTERVAL = 128
        private val retainedAudioExtensions = setOf(
            "mp3", "mp2", "aac", "adts", "m4a", "mp4", "flac", "wav", "wave", "ogg", "oga", "opus",
            "ape", "wma", "alac", "aif", "aiff", "aifc", "mka", "dsf", "dff", "wv", "tta", "mpc", "amr", "caf"
        )

        fun filesUnchanged(files: Map<String, FileStamp?>): Boolean = files.all { (path, stamp) ->
            localPath(path)?.let { fileStamp(it) == stamp } == true
        }

        private fun LocalStatsDb.TrackFingerprint?.matchingFingerprint(stamp: FileStamp?): String? =
            this?.fingerprint?.takeIf { stamp != null && mtimeMs == stamp.mtimeMs &&
                size == stamp.size && fileIdentity == stamp.identity }

        private fun localPath(raw: String): Path? {
            val value = raw.trim()
            if (value.isEmpty() || value.startsWith("\\\\") || value.startsWith("//")) return null
            val path = TrackVisibility.pathOf(value)?.takeIf { it.isAbsolute && it.fileName != null } ?: return null
            if (path.root.toString().startsWith("\\\\")) return null
            return path.normalize()
        }

        private fun fileStamp(path: Path): FileStamp? {
            val attributes = try {
                Files.readAttributes(path, BasicFileAttributes::class.java)
            } catch (_: IOException) {
                return null
            } catch (_: SecurityException) {
                return null
            }
            if (!attributes.isRegularFile) return null
            val modified = attributes.lastModifiedTime()
            val identity = listOf(modified.toString(), attributes.creationTime().toString(), attributes.fileKey()?.toString().orEmpty())
                .joinToString("|")
            return FileStamp(modified.toMillis(), attributes.size(), identity)
        }

        private fun sample(path: Path, stamp: FileStamp?): FileReading = FileReading(stamp, if (stamp == null) null else {
            PerformanceProbe.mark("TrackFingerprintIndex.sample")
            AudioFingerprint.compute(path)
        })

        private fun token(hostIdentity: String, tracks: Map<String, TrackMeta>, files: Map<Path, FileReading>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
                output.writeText(AudioFingerprint.VERSION)
                output.writeText(hostIdentity)
                output.writeInt(tracks.size)
                for (track in tracks.values) {
                    output.writeText(track.id)
                    output.writeText(track.title)
                    output.writeText(track.artist)
                    output.writeText(track.album)
                    output.writeText(track.albumArtist)
                    output.writeText(track.path)
                    output.writeLong(track.durationMs)
                }
                output.writeInt(files.size)
                for ((path, reading) in files) {
                    output.writeText(path.toString())
                    output.writeText(reading.stamp?.identity.orEmpty())
                    output.writeLong(reading.stamp?.size ?: -1)
                    output.writeText(reading.fingerprint.orEmpty())
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }

        private fun DataOutputStream.writeText(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }
    }
}
