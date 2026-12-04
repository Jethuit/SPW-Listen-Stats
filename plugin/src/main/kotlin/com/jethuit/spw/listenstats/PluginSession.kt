@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.jethuit.spw.listenstats

import com.jethuit.spw.listenstats.data.CoverCache
import com.jethuit.spw.listenstats.data.HostDatabase
import com.jethuit.spw.listenstats.data.LiveStore
import com.jethuit.spw.listenstats.data.PlaybackTrackerSession
import com.jethuit.spw.listenstats.data.SqliteDriver
import com.jethuit.spw.listenstats.data.StatsSnapshotPreload
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsStore
import com.jethuit.spw.listenstats.data.TrackFingerprintIndex
import com.jethuit.spw.listenstats.ui.EntryPlacementSession
import com.jethuit.spw.listenstats.ui.StatsViewModel
import com.jethuit.spw.listenstats.updates.UpdatesSession
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.FutureTask
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.EmptyCoroutineContext
import com.jethuit.spw.listenstats.ui.StatsNavigationHooks
import com.jethuit.spw.listenstats.ui.StatsTitlebarEntry
import com.jethuit.spw.listenstats.ui.StatsPageHook
import com.jethuit.spw.listenstats.ui.HostUiBridge
import com.jethuit.spw.listenstats.ui.HostUiRuntime
import com.jethuit.spw.listenstats.ui.HostUiIntegration
import com.jethuit.spw.listenstats.ui.HostUiCompatibility
import com.jethuit.spw.listenstats.ui.IncompatibleStatisticsUi
import com.jethuit.spw.listenstats.ui.HostBytecodeIndex
import com.jethuit.spw.listenstats.ui.StatsHostTransitionHooks
import com.jethuit.spw.listenstats.ui.HookFailurePolicy
import com.jethuit.spw.listenstats.ui.HookHandles
import com.jethuit.spw.listenstats.ui.HostHookInstallation
import com.jethuit.spw.listenstats.ui.UiPerformanceProbe
import com.jethuit.spw.listenstats.ui.QueueNotificationHooks
import com.jethuit.spw.listenstats.ui.StatsSidebarEntry

/** Owns the runtime from one successful enable through its matching disable. */
internal class PluginSession private constructor(private val context: PluginContext) : AutoCloseable {
    private val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.Default)
    private val storageLock = ReentrantLock()
    private val uiStartup = CompletableDeferred<Unit>(job)
    val fingerprints = TrackFingerprintIndex(scope, storageLock)

    val snapshotPreload = StatsSnapshotPreload(
        StatsSnapshotSession(::readStatistics, job), scope, preloadAfter = uiStartup,
        prepareFirstRead = { fingerprints.prepareCached(StatsStore::hostPath, StatsStore::hasLibraryAccess) }
    )
    val entryPlacement = EntryPlacementSession(scope)
    val statsViewModel = StatsViewModel(scope)
    val updates = UpdatesSession(scope)
    val covers = CoverCache(scope)
    val playback = PlaybackTrackerSession()
    private var integration: HostUiIntegration? = null

    private fun readStatistics() = storageLock.withLock {
        job.ensureActive()
        StatsStore.load()
    }

    private fun open() {
        UiPerformanceProbe.mark("plugin_start")
        PluginLog.info("start plugin ${context.pluginVersion} for SPW ${context.spwVersion}")
        StatsStore.initialize(context.pluginPath)
        playback.initialize()
        snapshotPreload.start()
        scope.launch {
            snapshotPreload.awaitInitialRead()
            fingerprints.start(StatsStore::hostPath, StatsStore::hasLibraryAccess)
        }
        entryPlacement.start()
        UiPerformanceProbe.mark("plugin_preload_started")
        val host = WorkshopApi.instance.javaClass
        integration = HostUiIntegration(
            source = {
                checkUiPermission()
                val compatibility = HostUiCompatibility.check(context.spwVersion, javaClass.classLoader, host.classLoader)
                PluginLog.info("Host UI compatibility: $compatibility")
                HostBytecodeIndex.source(host).also { PluginLog.info("Host bytecode source: $it") }
            },
            loader = host.classLoader,
            deferRelease = true,
            install = ::installHostUi,
            checkInstallAllowed = ::checkUiPermission,
            ready = ready@{
                if (current !== this) return@ready
                uiStartup.complete(Unit)
                val hooks = PluginState.registeredHooks
                val entryHint = when {
                    "titlebar" in hooks && "sidebar" in hooks -> null
                    "titlebar" in hooks -> "侧栏入口不可用，可从顶部统计图标或插件配置打开"
                    "sidebar" in hooks -> "顶部入口不可用，可从侧栏「统计」或插件配置打开"
                    else -> "顶部和侧栏入口不可用，请从插件配置打开"
                }
                if (entryHint != null) {
                    WorkshopApi.ui.toast(entryHint, WorkshopApi.Ui.ToastType.Warning)
                }
            },
            failed = failed@{ failure ->
                if (current !== this) return@failed
                // Public playback recording and statistics preparation remain independent
                // of internal UI integration, including permission failures.
                uiStartup.complete(Unit)
                PluginLog.error("Structural host UI discovery/installation failed", failure)
                val guidance = (failure as? IncompatibleStatisticsUi)?.guidance
                PluginState.uiCompatibilityWarning = guidance
                WorkshopApi.ui.toast(guidance?.let { "听歌记录已启用。$it" }
                    ?: "听歌记录已启用，但统计页面接入失败，请在插件配置中写入诊断日志",
                    WorkshopApi.Ui.ToastType.Warning)
            },
            report = { status ->
                if (current === this) {
                    PluginState.discoveryStatus = status
                    PluginLog.info("Host UI discovery: $status")
                }
            }
        ).also { it.start() }
        updates.start()
    }

    private fun checkUiPermission() {
        job.ensureActive()
        check(WorkshopApi.manager.isPermissionGranted(com.xuncorp.spw.workshop.api.PluginPermission.CLASS_TRANSFORM)) {
            "请授予类变换权限后重新启用插件"
        }
    }

    private fun installHostUi(bridge: HostUiBridge): AutoCloseable {
        val handles = HookHandles()
        val timings = linkedMapOf<String, Long>()
        fun <T> measure(group: String, action: () -> T): T {
            val started = System.nanoTime()
            try { return action() }
            finally { timings[group] = (System.nanoTime() - started) / 1_000_000 }
        }
        var complete = bridge.cacheable
        try {
            handles += HostUiRuntime.activate(bridge)
            handles += measure("transitions") {
                StatsHostTransitionHooks.register { method, parameters, callback ->
                    WorkshopApi.hookRegistrar.hookMethod(StatsHostTransitionHooks.TARGET_CLASS, method, parameters, callback)
                }
            }
            handles += measure("navigation") {
                StatsNavigationHooks.register { method, parameters, callback ->
                    WorkshopApi.hookRegistrar.hookMethod(bridge.targets.navigation.navigate.className, method, parameters, callback)
                }
            }
            handles += measure("page") {
                StatsPageHook.register(bridge) { target, method, caller, parameters, content ->
                    WorkshopApi.hookRegistrar.replaceComposable(target, method, caller, parameters, 50, content)
                }
            }
            PluginState.registeredHooks = setOf("page", "navigation", "page-transition", "page-isolation")
            // Full descriptors remain available in explicit diagnostics; keep startup logging compact.
            PluginLog.info("Core host UI hooks registered")
            try {
                handles += measure("titlebar") {
                    StatsTitlebarEntry.register(showTitlebar = { entryPlacement.showTitlebar }) { target, method, caller, parameters, content ->
                        WorkshopApi.hookRegistrar.afterComposable(target, method, caller, parameters, 50, content)
                    }
                }
                PluginState.registeredHooks += "titlebar"
            } catch (failure: Throwable) {
                if (HookFailurePolicy.noRetry(failure)) throw failure
                complete = false
                PluginLog.error("Optional titlebar entry unavailable", failure)
            }
            try {
                handles += measure("sidebar") {
                    StatsSidebarEntry.register(addHook = { target, method, caller, parameters, content ->
                        WorkshopApi.hookRegistrar.afterComposable(target, method, caller, parameters, 25, content)
                    }, replaceHook = { target, method, caller, parameters, content ->
                        WorkshopApi.hookRegistrar.replaceComposable(target, method, caller, parameters, 50, content)
                    }, showSidebar = { entryPlacement.showSidebar })
                }
                PluginState.registeredHooks += "sidebar"
            } catch (failure: Throwable) {
                if (HookFailurePolicy.noRetry(failure)) throw failure
                complete = false
                PluginLog.error("Optional sidebar entry unavailable", failure)
                if (failure is com.jethuit.spw.listenstats.ui.HookRegistrationFailure && !failure.rollbackComplete) throw failure
            }
            handles += entryPlacement.installed("sidebar" in PluginState.registeredHooks,
                "titlebar" in PluginState.registeredHooks)
            bridge.queueNotifications?.let { queueTargets ->
                try {
                    handles += measure("queue-notification") {
                        QueueNotificationHooks.register(queueTargets) { target, method, parameters, callback ->
                            WorkshopApi.hookRegistrar.hookMethod(target, method, parameters, callback)
                        }
                    }
                    PluginState.registeredHooks += "queue-notification"
                } catch (failure: Throwable) {
                    if (HookFailurePolicy.noRetry(failure)) throw failure
                    complete = false
                    bridge.queueRegistrationFailure = failure.message ?: failure.javaClass.simpleName
                    PluginLog.error("Optional silent queue insertion unavailable", failure)
                    if (failure is com.jethuit.spw.listenstats.ui.HookRegistrationFailure && !failure.rollbackComplete) throw failure
                }
            }
        } catch (failure: Throwable) {
            PluginState.registeredHooks = emptySet()
            throw measure("rollback") { handles.registrationFailed(failure) }
        } finally {
            PluginLog.info("Host UI install stages_ms=$timings")
        }
        val registered = PluginState.registeredHooks
        return HostHookInstallation(handles, complete, onClosed = {
            if (PluginState.registeredHooks === registered) PluginState.registeredHooks = emptySet()
        })
    }

    override fun close(): Unit = synchronized(lifecycleLock) {
        if (current !== this) return@synchronized
        try {
            statsViewModel.close()
        } finally {
            current = null
            job.cancel()
            try {
                entryPlacement.close()
                integration?.close()
            } finally {
                try {
                    playback.close()
                } finally {
                    try {
                        retireStorage()
                    } finally {
                        covers.close()
                        PluginState.discoveryStatus = "stopped"
                        PluginState.uiCompatibilityWarning = null
                        PluginState.statisticsFirstDrawAt = null
                    }
                }
            }
        }
    }

    private fun retireStorage() {
        if (storageLock.tryLock()) {
            try { closeStorage() } finally { storageLock.unlock() }
            return
        }
        // A canceled read may still be unwinding synchronous SQLite/merge code.
        // A subsequent enable waits for this release without making disable wait.
        val pending = FutureTask<Unit> {
            try { storageLock.withLock { closeStorage() } }
            catch (failure: Throwable) {
                PluginLog.error("Deferred statistics storage cleanup failed", failure)
                throw failure
            }
        }
        pendingStorageRelease = pending
        Dispatchers.IO.dispatch(EmptyCoroutineContext, pending)
    }

    private fun closeStorage() {
        try { LiveStore.close() }
        finally {
            try { HostDatabase.close() }
            finally { SqliteDriver.close() }
        }
    }

    companion object {
        private val lifecycleLock = Any()
        private var pendingStorageRelease: FutureTask<Unit>? = null
        @Volatile var current: PluginSession? = null
            private set

        fun start(context: PluginContext): PluginSession = synchronized(lifecycleLock) {
            current?.close()
            pendingStorageRelease?.get()
            pendingStorageRelease = null
            PluginState.pluginPath = context.pluginPath
            PluginState.pluginId = context.pluginId
            PluginState.spwVersion = context.spwVersion
            PluginState.pluginVersion = context.pluginVersion
            PluginSession(context).also { opened ->
                current = opened
                try { opened.open() }
                catch (failure: Throwable) {
                    runCatching { opened.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
            }
        }
    }
}
