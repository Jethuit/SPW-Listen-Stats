package com.jethuit.spw.listenstats.data

import androidx.compose.ui.text.font.FontFamily
import com.jethuit.spw.listenstats.PluginSession
import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.PageOptions
import com.jethuit.spw.listenstats.Prefs
import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.ui.HostAppearanceReader
import com.jethuit.spw.listenstats.ui.HostFont
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import com.jethuit.spw.listenstats.ui.UiPerformanceProbe
import kotlin.coroutines.coroutineContext

class PreparedStatistics internal constructor(
    val data: StatsData,
    val preferences: DisplayPreferences,
    val today: LocalDate,
    val options: PageOptions,
    val overview: PreparedOverview?,
    val checkedAtNanos: Long,
    val font: FontFamily?
) {
    internal fun refreshDelayMillis(): Long {
        val interval = preferences.refreshIntervalSeconds * 1_000L
        val age = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - checkedAtNanos)
        return (interval - age).coerceIn(0L, interval)
    }
}

/** One enable session owns its cache. Failed reads never replace a successful snapshot. */
class StatsSnapshotSession(
    private val read: () -> StatsData,
    private val preferences: () -> DisplayPreferences = Prefs::displayPreferences,
    private val hasAccess: () -> Boolean = { true },
    private val prepareHostFont: () -> FontFamily? = { null },
    parentJob: Job? = null
) {
    constructor() : this(StatsStore::load, null)

    internal constructor(read: () -> StatsData, parentJob: Job?) : this(read,
        Prefs::displayPreferences, StatsStore::hasLibraryAccess, {
        val appearance = HostAppearanceReader.read()
        HostFont.load(appearance.fontStrategy, appearance.customFontPath)
    }, parentJob)

    internal val pageActions = SupervisorJob(parentJob)
    private val mutex = Mutex()
    private var lastSuccess: StatsData? = null
    @Volatile var latest: PreparedStatistics? = null
        private set

    suspend fun reset(start: Long) = changeStatistics { BackupService.resetStatistics(start) }

    suspend fun restore(expectedStart: Long) = restore(StatisticsStart.Boundary.Valid(expectedStart))

    internal suspend fun restore(expectedStart: StatisticsStart.Boundary) =
        changeStatistics { BackupService.restoreStatistics(expectedStart) }

    internal enum class UndoResult { Empty, Cancelled, Undone }

    internal suspend fun undoLastImport(confirm: suspend () -> Boolean): UndoResult {
        val revision = withContext(Dispatchers.IO) { BackupService.undoRevision() }
            ?: return UndoResult.Empty
        if (!confirm()) return UndoResult.Cancelled
        withContext(Dispatchers.IO) {
            val operation = coroutineContext
            changeStatistics {
                check(hasAccess()) { "请先授权曲库读取权限" }
                BackupService.undoImport(revision, operation::ensureActive)
            }
        }
        return UndoResult.Undone
    }

    private suspend fun changeStatistics(change: () -> Unit) {
        mutex.lock()
        try {
            coroutineContext.ensureActive()
            change()
            lastSuccess = null
            latest = null
        } finally { mutex.unlock() }
    }

    suspend fun load(reuse: Boolean = false, selection: OverviewSelection? = null,
                     prepareFont: Boolean = false): PreparedStatistics {
        mutex.lock()
        try {
            coroutineContext.ensureActive()
            val previous = latest
            val hasLibraryAccess = hasAccess()
            val reused = hasLibraryAccess && reuse && previous != null && !previous.data.libraryAccessDenied
            val result = when {
                !hasLibraryAccess -> StatsStore.accessDenied()
                reused -> checkNotNull(previous).data
                else -> try { read() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { StatsData.empty(error = "统计数据读取失败：${failure.message}") }
            }
            val checkedAt = if (reused) checkNotNull(previous).checkedAtNanos else System.nanoTime()
            val data = when {
                result.libraryAccessDenied || result.error == null || reused -> result
                else -> lastSuccess?.copy(error = result.error, storageWarning = result.storageWarning) ?: result
            }
            // Drop previous access immediately, including when this work is canceled before publication.
            if (data.libraryAccessDenied) {
                lastSuccess = null
                latest = null
            }
            val display = preferences()
            val today = LocalDate.now()
            val options = display.pageOptions.withDateDefaults(today)
            val overview = if (data.libraryAccessDenied) null else withContext(Dispatchers.Default) {
                PreparedOverview.prepare(data, today, selection ?: OverviewSelection(today, options), previous?.overview)
            }
            val font = if (prepareFont) prepareHostFont() else previous?.font
            if (prepareFont) UiPerformanceProbe.mark("open_font_prepared")
            coroutineContext.ensureActive()
            if (data.error == null) lastSuccess = data
            return PreparedStatistics(data, display, today, options, overview, checkedAt, font).also { latest = it }
        } finally { mutex.unlock() }
    }
}

/** Preload without holding the UI thread; cancellation invalidates queued ready callbacks. */
internal class StatsSnapshotPreload(
    val session: StatsSnapshotSession,
    private val scope: CoroutineScope,
    initialize: () -> Unit = Prefs::initialize,
    preloadAfter: Deferred<Unit>? = null,
    prepareFirstRead: suspend () -> Unit = {}
) {
    private val preload = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
        UiPerformanceProbe.mark("preload_start")
        val initializeStarted = System.nanoTime()
        initialize()
        val initialized = System.nanoTime()
        // Preferences stay available for the entry's first frame. History IO and
        // aggregation wait until UI integration has finished competing for startup resources.
        if (preloadAfter != null) UiPerformanceProbe.mark("preload_wait_ui")
        preloadAfter?.await()
        ensureActive()
        val readStarted = System.nanoTime()
        UiPerformanceProbe.mark("preload_read_start")
        prepareFirstRead()
        val prepared = session.load(reuse = true, prepareFont = true)
        ensureActive()
        PluginLog.info("Statistics preload: preferences_ms=${(initialized - initializeStarted) / 1_000_000}; " +
            "ui_wait_ms=${(readStarted - initialized) / 1_000_000}; " +
            "read_ms=${(System.nanoTime() - readStarted) / 1_000_000}; error=${prepared.data.error != null}")
        UiPerformanceProbe.mark("preload_ready")
        prepared
    }

    fun start() { preload.start() }

    suspend fun awaitInitialRead() { preload.await() }

    fun prepareOpen(ready: () -> Unit) {
        val requested = System.nanoTime()
        UiPerformanceProbe.mark("open_prepare_requested")
        scope.launch(Dispatchers.IO) {
            preload.await()
            session.load(reuse = true, prepareFont = true)
            ensureActive()
            val prepared = System.nanoTime()
            UiPerformanceProbe.mark("open_prepare_complete", "prepare_ms=${(prepared - requested) / 1_000_000}")
            SwingUtilities.invokeLater {
                if (scope.isActive && session.pageActions.isActive) {
                    val edtQueueMs = (System.nanoTime() - prepared) / 1_000_000
                    UiPerformanceProbe.mark("open_ready", "edt_queue_ms=$edtQueueMs")
                    scope.launch(Dispatchers.IO) {
                        PluginLog.info("Statistics open: prepare_ms=${(prepared - requested) / 1_000_000}; " +
                            "edt_queue_ms=$edtQueueMs")
                    }
                    ready()
                }
            }
        }
    }
}

/** Public entry points also support the isolated page and navigation checks. */
object StatsSnapshots {
    private class Standalone(val scope: CoroutineScope, val preload: StatsSnapshotPreload)

    @Volatile private var standalone: Standalone? = null
    val current: StatsSnapshotSession? get() = preload()?.session

    fun start(session: StatsSnapshotSession = StatsSnapshotSession(), initialize: () -> Unit = Prefs::initialize,
              preloadAfter: Deferred<Unit>? = null) {
        stop()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val preload = StatsSnapshotPreload(session, scope, initialize, preloadAfter)
        standalone = Standalone(scope, preload)
        preload.start()
    }

    fun stop() {
        val previous = standalone ?: return
        standalone = null
        previous.preload.session.pageActions.cancel()
        previous.scope.cancel()
        HostDatabase.close()
    }

    fun prepareOpen(ready: () -> Unit) {
        val preload = preload()
        if (preload == null) ready() else preload.prepareOpen(ready)
    }

    private fun preload(): StatsSnapshotPreload? = PluginSession.current?.snapshotPreload ?: standalone?.preload
}
