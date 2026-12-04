package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginSession
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicLong

object BackupService {
    private val operationSequence = AtomicLong(0)
    private const val PREVIOUS = "imported.previous.json"
    private const val ALTERNATE = "imported.previous-alt.json"
    private const val UNDO_KEY = "localUndoSlot"

    private data class LegacyFileSignature(
        val path: Path,
        val modifiedMillis: Long,
        val size: Long,
        val fileKey: String
    ) {
        fun encode(): String = "$modifiedMillis:$size:$fileKey"
    }

    private data class CachedImport(
        val directory: Path,
        val revision: Long,
        val bundle: BackupBundle
    )

    private var cachedDirectory: Path? = null
    private var observedLegacySignature: LegacyFileSignature? = null
    private var cache: CachedImport? = null
    private var inputRevision = 0L

    private fun currentDirectory(): Path = DataFiles.directory().toAbsolutePath().normalize()

    private fun legacyImportedFile(directory: Path): Path = directory.resolve("imported.json")

    private fun legacySignature(directory: Path): LegacyFileSignature? {
        val path = legacyImportedFile(directory)
        if (!Files.isRegularFile(path)) return null
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
        return LegacyFileSignature(
            path = path,
            modifiedMillis = attributes.lastModifiedTime().toMillis(),
            size = attributes.size(),
            fileKey = attributes.fileKey()?.toString().orEmpty()
        )
    }

    /** Cheap change token for imported backups and statistics start; reading remains lazy. */
    @Synchronized fun revision(): Long {
        val directory = currentDirectory()
        val legacySig = legacySignature(directory)
        if (directory != cachedDirectory || legacySig != observedLegacySignature) {
            cachedDirectory = directory
            observedLegacySignature = legacySig
            cache = null
            inputRevision++
        }
        return inputRevision
    }

    @Synchronized fun resetStatistics(start: Long) {
        StatisticsStart.save(start)
        inputRevision++
    }

    @Synchronized internal fun restoreStatistics(expectedStart: Long) {
        require(expectedStart > 0)
        check(StatisticsStart.read() == expectedStart) { "统计起点已变化，请重新选择恢复" }
        StatisticsStart.clear()
        inputRevision++
    }

    /**
     * Migrates legacy `imported.json` (and any valid undo checkpoint) into `listen-stats.db`
     * without modifying or deleting the original JSON files on disk.
     */
    private fun ensureLegacySyncedLocked(directory: Path) {
        val legacySig = legacySignature(directory) ?: return
        val encodedSig = legacySig.encode()
        val dbExists = Files.isRegularFile(LocalStatsDb.databasePath(directory))
        val migratedSig = if (dbExists) {
            LocalStatsDb.readMeta(directory, LocalStatsDb.META_MIGRATED_IMPORTED_SIG)
        } else null
        if (migratedSig == encodedSig) return

        val before = legacySignature(directory)
        val currentBundle = BackupCodec.read(legacySig.path)
        val after = legacySignature(directory)
        require(before == after) { "备份在读取期间发生变化，请重试" }

        val batches = mutableListOf<Pair<String, BackupBundle>>()
        val previousSlot = detectLegacyUndoSlot(legacySig.path)
        if (previousSlot != null) {
            val previousBundle = runCatching { BackupCodec.read(previousSlot) }.getOrNull()
            if (previousBundle != null &&
                (previousBundle.events.isNotEmpty() || previousBundle.legacy.hours.isNotEmpty() ||
                    previousBundle.legacy.tracks.isNotEmpty())) {
                batches += previousSlot.fileName.toString() to previousBundle
                val existingExact = previousBundle.events.toHashSet()
                val deltaEvents = currentBundle.events.filterNot { it in existingExact }
                batches += legacySig.path.fileName.toString() to BackupBundle(deltaEvents, currentBundle.legacy)
            } else {
                batches += legacySig.path.fileName.toString() to currentBundle
            }
        } else {
            batches += legacySig.path.fileName.toString() to currentBundle
        }
        LocalStatsDb.replaceImportedFromLegacyJson(directory, encodedSig, batches)
        PluginLog.info("migrated imported.json into listen-stats.db (${batches.size} batch(es))")
    }

    private fun detectLegacyUndoSlot(current: Path): Path? = runCatching {
        val root = Json.parseToJsonElement(Files.readString(current)).jsonObject
        val name = root[UNDO_KEY]?.jsonPrimitive?.contentOrNull ?: PREVIOUS
        if (name != PREVIOUS && name != ALTERNATE) return@runCatching null
        current.resolveSibling(name).takeIf { Files.isRegularFile(it) }
    }.getOrNull()

    @Synchronized internal fun importedBundle(): BackupBundle = imported()

    @Synchronized internal fun prepareRollupInputs(expectedRevision: Long): Boolean {
        if (revision() != expectedRevision) return false
        ensureLegacySyncedLocked(currentDirectory())
        return revision() == expectedRevision
    }

    @Synchronized private fun imported(): BackupBundle {
        val rev = revision()
        val directory = currentDirectory()
        cache?.takeIf { it.directory == directory && it.revision == rev }?.let { return it.bundle }
        ensureLegacySyncedLocked(directory)
        val bundle = if (Files.isRegularFile(LocalStatsDb.databasePath(directory))) {
            val raw = LocalStatsDb.readAllImported(directory)
            if (raw.events.isEmpty()) raw
            else raw.copy(events = ListeningEvents.union(raw.events))
        } else {
            BackupBundle(emptyList())
        }
        cache = CachedImport(directory, rev, bundle)
        return bundle
    }

    @Synchronized fun undoRevision(): Long? {
        val rev = revision()
        val directory = currentDirectory()
        ensureLegacySyncedLocked(directory)
        if (!Files.isRegularFile(LocalStatsDb.databasePath(directory))) return null
        return if (LocalStatsDb.latestImportBatchId(directory) == null) null else rev
    }

    @Synchronized fun undoImport(expectedRevision: Long) = undoImport(expectedRevision) {}

    @Synchronized internal fun undoImport(expectedRevision: Long, checkActive: () -> Unit) {
        checkActive()
        check(revision() == expectedRevision) { "导入记录已变化，请重新选择撤销" }
        val directory = currentDirectory()
        ensureLegacySyncedLocked(directory)
        checkActive()
        val deleted = LocalStatsDb.deleteLatestImportBatch(directory)
        check(deleted) { "没有可撤销的导入" }
        cache = null
        inputRevision++
    }

    @Synchronized fun importFile(file: Path): BackupBundle {
        val directory = currentDirectory()
        revision()
        ensureLegacySyncedLocked(directory)
        val incoming = BackupCodec.read(file)
        val existing = if (Files.isRegularFile(LocalStatsDb.databasePath(directory))) {
            LocalStatsDb.readAllImported(directory)
        } else {
            BackupBundle(emptyList())
        }
        val existingExact = existing.events.toHashSet()
        val correctedIncoming = LiveStore.correctImportedEvents(incoming.events)
        val batchEvents = correctedIncoming.filterNot { it in existingExact }
        LocalStatsDb.appendImportBatch(
            directory = directory,
            sourceName = file.fileName?.toString() ?: "backup",
            events = batchEvents,
            legacy = incoming.legacy
        )
        cache = null
        inputRevision++
        return incoming
    }

    @Synchronized fun exportFile(file: Path, data: StatsData) {
        check(data.importedRevision == null || data.importedRevision == revision()) { "导入记录已更新，请刷新统计后再导出" }
        val existing = imported()
        val bundle = BackupCodec.union(
            BackupBundle(LiveStore.correctImportedEvents(withLocalFingerprints(data.events))),
            existing.copy(events = LiveStore.correctImportedEvents(existing.events))
        )
        val start = StatisticsStart.read()
        val exported = if (start == 0L) bundle else BackupBundle(
            bundle.events.mapNotNull { it.since(start) }, bundle.legacy.since(start)
        )
        BackupCodec.writeAtomic(file, exported)
    }

    private fun withLocalFingerprints(events: List<ListeningEvent>): List<ListeningEvent> {
        val fingerprints = PluginSession.current?.fingerprints?.snapshotForRecording() ?: return events
        val source = DataFiles.sourceId()
        val byTrack = HashMap<TrackMeta, String?>()
        return events.map { event ->
            if (event.audioFingerprint != null || event.libraryId != source || event.track.path.isBlank()) return@map event
            val track = event.track
            val digest = if (track in byTrack) byTrack[track] else fingerprints.fingerprint(track).also { byTrack[track] = it }
            if (digest == null) event else event.copy(audioFingerprint = digest)
        }
    }

    suspend fun export(data: StatsData) {
        val operationId = operationSequence.incrementAndGet()
        PluginLog.info("backup export requested operation=$operationId thread=${Thread.currentThread().name} events=${data.events.size}")
        if (!StatsStore.hasLibraryAccess() || data.libraryAccessDenied) {
            WorkshopApi.ui.toast("请先授权曲库读取权限", WorkshopApi.Ui.ToastType.Warning)
            return
        }
        val file = BackupDialogs.chooseFile(export = true) ?: return
        PluginLog.info("backup export selected operation=$operationId path=${file.toAbsolutePath()}")
        if (withContext(Dispatchers.IO) { Files.exists(file) }) {
            val overwrite = BackupDialogs.confirm("导出备份", "替换现有备份文件？")
            PluginLog.info("backup overwrite decision operation=$operationId accepted=$overwrite")
            if (!overwrite) return
        }
        try {
            withContext(Dispatchers.IO) {
                check(StatsStore.hasLibraryAccess()) { "请先授权曲库读取权限" }
                val latest = if (data.importedRevision != null && data.importedRevision != revision()) {
                    StatsStore.load().also { check(it.error == null) { it.error.orEmpty() } }
                } else data
                exportFile(file, latest)
            }
            PluginLog.info("backup export completed operation=$operationId path=${file.toAbsolutePath()} bytes=${runCatching { Files.size(file) }.getOrDefault(-1L)}")
            WorkshopApi.ui.toast("已导出听歌统计备份", WorkshopApi.Ui.ToastType.Success)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) { report("导出", failure) }
    }

    suspend fun importBackup(): Boolean {
        val operationId = operationSequence.incrementAndGet()
        PluginLog.info("backup import requested operation=$operationId thread=${Thread.currentThread().name}")
        val path = BackupDialogs.chooseFile(export = false) ?: return false
        PluginLog.info("backup import selected operation=$operationId path=${path.toAbsolutePath()} bytes=${runCatching { Files.size(path) }.getOrDefault(-1L)}")
        return try {
            val incoming = withContext(Dispatchers.IO) { importFile(path) }
            if (incoming.legacy.hours.isNotEmpty() || incoming.legacy.tracks.isNotEmpty()) {
                BackupDialogs.message("旧版备份已兼容导入",
                    "已合并备份。旧版汇总没有会话 ID，按小时和次数取较大值保留，可能少计重叠日期中的不同收听。")
            }
            PluginLog.info("backup import completed operation=$operationId path=${path.toAbsolutePath()} events=${incoming.events.size} legacyHours=${incoming.legacy.hours.size} legacyTracks=${incoming.legacy.tracks.size}")
            WorkshopApi.ui.toast("已合并备份，重复会话不会重复累计", WorkshopApi.Ui.ToastType.Success)
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) { report("导入", failure); false }
    }

    fun mergeWithLive(host: StatsData, visibility: TrackVisibility.Snapshot = TrackVisibility.Snapshot()): StatsData {
        val bundle = try { imported() } catch (failure: Exception) {
            PluginLog.error("reading imported backup failed", failure)
            return LiveStore.merge(host, trackVisible = visibility::isVisible).copy(error = listOfNotNull(host.error,
                "备份读取失败，原文件已保留：${failure.message}").joinToString("；"))
        }
        val legacy = bundle.legacy.since(host.statisticsStart)
        val visibleLegacyTracks = legacy.tracks.filterValues(visibility::isVisible)
        val visibleLegacy = legacy.copy(
            tracks = visibleLegacyTracks,
            counts = legacy.counts.filterKeys { it in visibleLegacyTracks }
        )
        return BackupCodec.applyLegacy(
            LiveStore.merge(host, bundle.events, visibility::isVisible), visibleLegacy)
    }

    internal suspend fun report(action: String, failure: Throwable) {
        PluginLog.error("backup $action failed", failure)
        // Error reporting is best effort; the original failure remains in the log.
        try { BackupDialogs.message("$action 失败", "$action 失败：${failure.message}", error = true) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (problem: Exception) { PluginLog.error("showing backup $action error failed", problem) }
    }
}
