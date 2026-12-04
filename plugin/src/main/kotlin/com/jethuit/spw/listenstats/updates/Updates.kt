package com.jethuit.spw.listenstats.updates

import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginSession
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.Prefs
import com.jethuit.spw.listenstats.data.DataFiles
import com.xuncorp.spw.workshop.api.WorkshopApi
import javax.swing.SwingUtilities
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class UpdatesSession(private val scope: CoroutineScope) {
    private val status = MutableStateFlow(UpdateNotice())
    val notice = status.asStateFlow()
    @Volatile private var ready: Deferred<UpdateChecker>? = null
    @Volatile private var remindersEnabled = false

    fun start() {
        check(ready == null)
        val version = PluginState.pluginVersion
        val path = DataFiles.directory().resolve("update-check.json")
        val checker = scope.async(Dispatchers.IO) {
            UpdateChecker(version, path,
                enabled = { (Prefs.microsoftStoreEdition() == true).also { remindersEnabled = it } },
                changed = { if (scope.isActive) status.value = it },
                notify = { release -> SwingUtilities.invokeLater {
                    if (scope.isActive && remindersEnabled) runCatching {
                        WorkshopApi.ui.toast("听歌统计有新正式版本 ${release.label}，可在“关于”中查看。",
                            WorkshopApi.Ui.ToastType.Success)
                    }.onFailure { PluginLog.info("showing update reminder failed") }
                } })
        }
        ready = checker
        scope.launch(Dispatchers.IO) {
            val engine = checker.await()
            delay(30_000)
            while (isActive) {
                engine.check(manual = false)
                delay(60_000)
            }
        }
    }

    fun checkManually() {
        if (!scope.isActive) return
        val checker = ready
        if (checker == null) {
            status.value = UpdateNotice(message = "更新检查尚未就绪，请重新启用插件后重试。", error = true)
            return
        }
        scope.launch(Dispatchers.IO) { checker.await().check(manual = true) }
    }

    fun preferenceChanged(enabled: Boolean) { remindersEnabled = enabled }

}

object Updates {
    private val standalone by lazy { UpdatesSession(CoroutineScope(SupervisorJob() + Dispatchers.IO)) }
    internal val current get() = PluginSession.current?.updates ?: standalone
    val notice get() = current.notice
    fun checkManually() = current.checkManually()
    fun preferenceChanged(enabled: Boolean) = current.preferenceChanged(enabled)
}
