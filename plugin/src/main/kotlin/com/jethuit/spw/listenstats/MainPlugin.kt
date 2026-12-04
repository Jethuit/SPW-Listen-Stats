@file:OptIn(UnstableSpwWorkshopApi::class)
@file:Suppress("unused")

package com.jethuit.spw.listenstats

import com.jethuit.spw.listenstats.data.BackupDialogs
import com.jethuit.spw.listenstats.data.BackupService
import com.jethuit.spw.listenstats.data.StatisticsStart
import com.jethuit.spw.listenstats.data.StatsSnapshotSession.UndoResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.jethuit.spw.listenstats.ui.StatsNavigationHooks
import com.jethuit.spw.listenstats.ui.HostCapabilitySnapshot

class MainPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {
    private var session: PluginSession? = null

    @Synchronized override fun start() {
        session = PluginSession.start(pluginContext)
    }

    @Synchronized override fun stop() {
        PluginLog.info("stop plugin")
        val previous = session
        session = null
        previous?.close()
    }

    override fun delete() {
        PluginLog.info("delete plugin")
    }

    override fun update() {
        PluginLog.info("update plugin")
    }

    companion object {
        @JvmStatic
        fun openStats() {
            val session = PluginSession.current ?: return
            PluginLog.info("openStats requested from preference")
            javax.swing.SwingUtilities.invokeLater {
                if (PluginSession.current !== session) return@invokeLater
                val warning = PluginState.uiCompatibilityWarning
                if (warning == null) StatsNavigationHooks.openStats()
                else WorkshopApi.ui.toast(warning, WorkshopApi.Ui.ToastType.Warning)
            }
        }

        @JvmStatic
        fun resetStatistics() {
            val session = PluginSession.current?.snapshotPreload?.session ?: return
            CoroutineScope(session.pageActions + Dispatchers.Main).launch {
                try {
                    if (!BackupDialogs.confirm("重置统计数据", "从现在开始重新统计？SPW 的听歌历史和已有备份会保留。")) return@launch
                    val start = System.currentTimeMillis()
                    withContext(Dispatchers.IO) { session.reset(start) }
                    WorkshopApi.ui.toast("已从现在开始重新统计", WorkshopApi.Ui.ToastType.Success)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    PluginLog.error("reset statistics failed", failure)
                    WorkshopApi.ui.toast("重置失败，请查看诊断日志", WorkshopApi.Ui.ToastType.Warning)
                }
            }
        }

        @JvmStatic
        fun restoreStatistics() {
            val session = PluginSession.current?.snapshotPreload?.session ?: return
            CoroutineScope(session.pageActions + Dispatchers.Main).launch {
                try {
                    val start = withContext(Dispatchers.IO) { StatisticsStart.read() }
                    if (start == 0L) {
                        WorkshopApi.ui.toast("当前没有设置统计起点", WorkshopApi.Ui.ToastType.Success)
                        return@launch
                    }
                    if (!BackupDialogs.confirm("恢复全部统计", "取消统计起点，重新计入重置前后仍保留的收听记录？")) return@launch
                    withContext(Dispatchers.IO) { session.restore(start) }
                    WorkshopApi.ui.toast("已取消统计起点，重新打开听歌统计即可查看", WorkshopApi.Ui.ToastType.Success)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    PluginLog.error("restore statistics failed", failure)
                    val message = if (failure is IllegalStateException) failure.message else null
                    WorkshopApi.ui.toast(message ?: "恢复失败，请查看诊断日志", WorkshopApi.Ui.ToastType.Warning)
                }
            }
        }

        @JvmStatic
        fun undoLastImport() {
            val session = PluginSession.current?.snapshotPreload?.session ?: return
            CoroutineScope(session.pageActions + Dispatchers.Main).launch {
                try {
                    val result = session.undoLastImport {
                        BackupDialogs.confirm("撤销上次导入", "恢复到上次导入前的统计？本机新听的记录会保留。")
                    }
                    when (result) {
                        UndoResult.Empty -> WorkshopApi.ui.toast("当前没有可撤销的导入记录", WorkshopApi.Ui.ToastType.Success)
                        UndoResult.Cancelled -> Unit
                        UndoResult.Undone -> WorkshopApi.ui.toast("已撤销上次导入", WorkshopApi.Ui.ToastType.Success)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    BackupService.report("撤销导入", failure)
                }
            }
        }

        @JvmStatic
        fun writeDiagnostics() {
            val session = PluginSession.current ?: return
            session.scope.launch(Dispatchers.IO) {
                val result = runCatching {
                    val dir = com.jethuit.spw.listenstats.data.DataFiles.directory()
                    val permissions = com.xuncorp.spw.workshop.api.PluginPermission.values().associate { permission ->
                        permission.name to runCatching { WorkshopApi.manager.isPermissionGranted(permission) }
                            .fold({ it.toString() }, { "unavailable" })
                    }
                    val source = runCatching { java.nio.file.Files.readString(dir.resolve("source-id.txt")).trim() }
                        .getOrDefault("unavailable")
                    val capabilities = HostCapabilitySnapshot.capture()
                    PluginLog.diagnostics(buildString {
                        appendLine("plugin=${PluginState.pluginVersion}; spw=${PluginState.spwVersion}")
                        appendLine("java=${System.getProperty("java.version")}; os=${System.getProperty("os.name")}")
                        appendLine("zone=${java.time.ZoneId.systemDefault()}; permissions=$permissions")
                        appendLine("dataDirectory=$dir; database=${com.jethuit.spw.listenstats.data.StatsStore.diagnosticPath()}")
                        appendLine("databaseCandidates=${com.jethuit.spw.listenstats.data.StatsStore.diagnosticCandidates()}")
                        appendLine("sourceId=$source; registeredHooks=${PluginState.registeredHooks} (registration only)")
                        appendLine(capabilities.diagnosticText())
                        appendLine("uiCompatibilityWarning=${PluginState.uiCompatibilityWarning}; statisticsFirstDrawAt=${PluginState.statisticsFirstDrawAt}")
                        appendLine("materialBridgeActive=${com.jethuit.spw.listenstats.ui.StatsHostState.materialBridgeAvailable}; pageIsolationHook=${capabilities.targets?.layer ?: "unavailable"}")
                        appendLine("navigationReady=${StatsNavigationHooks.navigatorReady}; statisticsVisible=${com.jethuit.spw.listenstats.ui.StatsHostState.visible}")
                        appendLine(session.playback.diagnostics())
                        append("storageError=${com.jethuit.spw.listenstats.data.LiveStore.storageError() ?: "none"}")
                    })
                }
                ensureActive()
                withContext(Dispatchers.Main) {
                    val file = result.getOrNull()
                    WorkshopApi.ui.toast(if (file != null) "诊断日志已写入：${file.absolutePath}" else "诊断日志写入失败，请查看宿主日志",
                        if (file != null) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning)
                }
            }
        }
    }
}
