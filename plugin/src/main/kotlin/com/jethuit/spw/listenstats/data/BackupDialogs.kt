package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import kotlinx.coroutines.suspendCancellableCoroutine
import java.awt.EventQueue
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object BackupDialogs {
    // Keep modal show off the host Compose event loop. Each continuation owns its own window.
    private suspend fun <T> show(title: String, create: () -> Pair<JDialog, () -> T>): T =
        suspendCancellableCoroutine { continuation ->
            val window = AtomicReference<JDialog?>()
            continuation.invokeOnCancellation {
                EventQueue.invokeLater { window.get()?.dispose() }
            }
            thread(isDaemon = true, name = "ListenStats-BackupDialog") {
                if (!continuation.isActive) return@thread
                try {
                    val (dialog, result) = create()
                    window.set(dialog)
                    dialog.addWindowListener(object : WindowAdapter() {
                        override fun windowOpened(event: WindowEvent) {
                            if (!continuation.isActive) dialog.dispose()
                        }
                    })
                    if (continuation.isActive) {
                        PluginLog.info("backup dialog opened title=$title")
                        dialog.isVisible = true
                        if (continuation.isActive) continuation.resume(result())
                    }
                } catch (failure: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(failure)
                } finally {
                    window.getAndSet(null)?.dispose()
                }
            }
        }

    suspend fun chooseFolder(title: String): Path? = choose(title, folder = true)

    suspend fun chooseFile(export: Boolean): Path? =
        choose(if (export) "导出听歌统计备份" else "导入听歌统计备份", export = export)

    private suspend fun choose(title: String, export: Boolean = false, folder: Boolean = false): Path? {
        return show(title) {
            val chooser = object : JFileChooser() { fun window() = createDialog(null) }
            chooser.dialogTitle = title
            chooser.dialogType = if (export) JFileChooser.SAVE_DIALOG else JFileChooser.OPEN_DIALOG
            if (folder) {
                chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                chooser.isAcceptAllFileFilterUsed = false
                chooser.approveButtonText = "选择文件夹"
            } else if (export) {
                val compressed = FileNameExtensionFilter("听歌统计压缩备份 (*.spwstats.gz)", "gz")
                val plain = FileNameExtensionFilter("JSON 备份 (*.json)", "json")
                chooser.addChoosableFileFilter(compressed)
                chooser.addChoosableFileFilter(plain)
                chooser.fileFilter = compressed
                chooser.selectedFile = java.io.File("spw-listen-stats-${LocalDate.now()}${BackupCodec.DEFAULT_EXTENSION}")
            } else {
                chooser.fileFilter = FileNameExtensionFilter("听歌统计备份 (*.spwstats.gz, *.json)", "gz", "json")
            }
            val dialog = chooser.window()
            var selected: Path? = null
            chooser.addActionListener {
                if (it.actionCommand == JFileChooser.APPROVE_SELECTION) selected = chooser.selectedFile?.toPath()
                dialog.dispose()
            }
            dialog to { selected }
        }
    }

    suspend fun confirmArchive(title: String, details: String): Boolean = show(title) {
        val preview = JTextArea(details, 13, 52).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            caretPosition = 0
        }
        val options = arrayOf("归档并移除原件", "取消")
        val pane = JOptionPane(JScrollPane(preview), JOptionPane.QUESTION_MESSAGE, JOptionPane.DEFAULT_OPTION,
            null, options, options.last())
        pane.createDialog(null, title) to { pane.value == options.first() }
    }

    suspend fun confirm(title: String, text: String): Boolean = show(title) {
        val pane = JOptionPane(text, JOptionPane.QUESTION_MESSAGE, JOptionPane.YES_NO_OPTION)
        pane.createDialog(null, title) to { pane.value == JOptionPane.YES_OPTION }
    }

    suspend fun message(title: String, text: String, error: Boolean = false) = show(title) {
        val pane = JOptionPane(text, if (error) JOptionPane.ERROR_MESSAGE else JOptionPane.INFORMATION_MESSAGE)
        pane.createDialog(null, title) to { Unit }
    }
}
