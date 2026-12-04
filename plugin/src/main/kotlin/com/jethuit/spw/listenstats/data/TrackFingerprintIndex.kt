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
    private val storageLock: Lock = ReentrantLock()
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

    @Synchronized fun start(hostPath: () -> Path?, allowed: () -> Boolean) {
        if (scanner != null || !scope.isActive) return
        val directory = DataFiles.directory()
        permitted = allowed
        scanner = scope.launch(Dispatchers.IO) {
            var warned = false
            try {
                while (isActive) {
                    val path = if (allowed()) hostPath() else null
                    val next = try {
                        path?.let { scan(it, directory, allowed, activeCatalog = true, coroutineContext) }
                            .also { warned = false }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (!warned) PluginLog.error("reading audio fingerprint catalog failed", failure)
                        warned = true
                        null
                    }
                    ensureActive()
                    val retained = published?.takeIf { it.token == next?.token && it.filesUnchanged() }
                    published = if (allowed() && hostPath() == path) retained ?: next else null
                    delay(REFRESH_INTERVAL_MS)
                }
            } finally {
                published = null
            }
        }
    }

    /** Deterministic scanner entry for isolated diagnostics and tests. */
    internal suspend fun scan(hostPath: Path): Snapshot? = withContext(Dispatchers.IO) {
        scan(hostPath, DataFiles.directory(), allowed = { true }, activeCatalog = false, coroutineContext)
    }

    private fun scan(
        hostPath: Path,
        directory: Path,
        allowed: () -> Boolean,
        activeCatalog: Boolean,
        operation: CoroutineContext
    ): Snapshot? {
        val reader = storageLock.withLock {
            operation.ensureActive()
            if (!allowed()) return null
            HostDatabase.TrackCatalogReader(hostPath)
        }
        reader.use {
            val catalog = reader.read() ?: reader.read() ?: return null
            val current = if (activeCatalog) published else null
            val sameCatalog = current?.hasCatalog(reader.identityToken, catalog.tracks) == true
            if (current != null && !sameCatalog) published = null

            val stored = storageLock.withLock {
                operation.ensureActive()
                if (!allowed()) return null
                runCatching { LocalStatsDb.readTrackFingerprints(directory) }
                    .onFailure { PluginLog.error("reading cached audio fingerprints failed", it) }
                    .getOrDefault(emptyMap())
            }
            val trackPaths = HashMap<String, Path>()
            val files = LinkedHashMap<Path, FileReading>()
            val updates = ArrayList<LocalStatsDb.TrackFingerprint>()
            for ((index, track) in catalog.tracks.values.withIndex()) {
                operation.ensureActive()
                if (index % PERMISSION_CHECK_INTERVAL == 0 && !allowed()) return null
                val path = localPath(track.path) ?: continue
                trackPaths[track.id] = path
                if (files.containsKey(path)) continue

                val stamp = fileStamp(path)
                val cached = stored[path.toString()]
                val cachedFingerprint = cached?.fingerprint?.takeIf {
                    stamp != null && cached.mtimeMs == stamp.mtimeMs && cached.size == stamp.size &&
                        cached.fileIdentity == stamp.identity && it.startsWith("${AudioFingerprint.VERSION}:")
                }
                val reading = if (cachedFingerprint == null) sample(path, stamp) else FileReading(stamp, cachedFingerprint)
                if (cachedFingerprint == null && stamp != null && stamp != fileStamp(path)) return null
                files[path] = reading
                val fingerprint = reading.fingerprint
                if (current != null && sameCatalog && !current.hasFile(path, reading)) published = null
                if (stamp != null && cachedFingerprint == null && fingerprint != null) {
                    updates += LocalStatsDb.TrackFingerprint(path.toString(), stamp.mtimeMs, stamp.size, fingerprint, stamp.identity)
                    if (updates.size == WRITE_BATCH_SIZE && !persist(operation, allowed, directory, updates)) return null
                }
            }
            if (!reader.stillMatches(catalog) || !persist(operation, allowed, directory, updates)) return null
            return Snapshot(reader.identityToken, catalog.tracks, trackPaths, files)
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
        private val files: Map<Path, FileReading>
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
        fun candidates(hash: String): List<TrackMeta> = byFingerprint[hash].orEmpty()

        fun fingerprint(track: TrackMeta): String? {
            val path = trackPaths[track.id] ?: return null
            if (localPath(track.path) != path) return null
            val reading = files[path] ?: return null
            observed.putIfAbsent(path, reading)
            return reading.fingerprint.takeIf { reading.stamp == fileStamp(path) }
        }

        /** Only historical local audio files without a stored fingerprint need this slow path. */
        fun fingerprintByRetainedPath(track: TrackMeta): String? {
            val path = localPath(track.path) ?: return null
            val extension = path.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (extension !in retainedAudioExtensions) return null
            val stamp = fileStamp(path)
            val cached = files[path]?.takeIf { it.fingerprint != null } ?: retained[path]
            val reading = cached?.takeIf { it.stamp == stamp } ?: sample(path, stamp).also {
                if (it.fingerprint != null) retained[path] = it
            }
            observed.putIfAbsent(path, reading)
            return reading.fingerprint.takeIf { reading.stamp == fileStamp(path) }
        }

        fun filesUnchanged(): Boolean = observed.all { (path, reading) -> fileStamp(path) == reading.stamp }
    }

    internal data class FileReading(val stamp: FileStamp?, val fingerprint: String?)
    internal data class FileStamp(val mtimeMs: Long, val size: Long, val identity: String)

    private companion object {
        const val REFRESH_INTERVAL_MS = 30_000L
        const val WRITE_BATCH_SIZE = 128
        const val PERMISSION_CHECK_INTERVAL = 128
        val retainedAudioExtensions = setOf(
            "mp3", "mp2", "aac", "adts", "m4a", "mp4", "flac", "wav", "wave", "ogg", "oga", "opus",
            "ape", "wma", "alac", "aif", "aiff", "aifc", "mka", "dsf", "dff", "wv", "tta", "mpc", "amr", "caf"
        )

        fun localPath(raw: String): Path? {
            val value = raw.trim()
            if (value.isEmpty() || value.startsWith("\\\\") || value.startsWith("//")) return null
            val path = TrackVisibility.pathOf(value)?.takeIf { it.isAbsolute && it.fileName != null } ?: return null
            if (path.root.toString().startsWith("\\\\")) return null
            return path.normalize()
        }

        fun fileStamp(path: Path): FileStamp? {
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

        fun sample(path: Path, stamp: FileStamp?): FileReading =
            FileReading(stamp, if (stamp == null) null else AudioFingerprint.compute(path))

        fun token(hostIdentity: String, tracks: Map<String, TrackMeta>, files: Map<Path, FileReading>): String {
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

        fun DataOutputStream.writeText(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }
    }
}
