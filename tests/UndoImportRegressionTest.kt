import com.jethuit.spw.listenstats.DisplayPreferences
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.BackupBundle
import com.jethuit.spw.listenstats.data.BackupCodec
import com.jethuit.spw.listenstats.data.BackupService
import com.jethuit.spw.listenstats.data.ListeningEvent
import com.jethuit.spw.listenstats.data.ListeningSpan
import com.jethuit.spw.listenstats.data.LiveStore
import com.jethuit.spw.listenstats.data.StatsData
import com.jethuit.spw.listenstats.data.StatsSnapshotSession
import com.jethuit.spw.listenstats.data.StatsSnapshotSession.UndoResult
import com.jethuit.spw.listenstats.data.StatsSnapshots
import com.jethuit.spw.listenstats.data.TrackMeta
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

fun main(args: Array<String>) {
    try {
        checkConfigurationUndo(Path.of(args.single()))
    } finally {
        LiveStore.close()
    }
}

fun checkConfigurationUndo(root: Path) = runBlocking {
    Files.createDirectories(root)
    PluginState.pluginPath = root.resolve("workshop/plugins/listenstats").toString()
    PluginState.pluginId = "com.jethuit.spw.listenstats"
    LiveStore.load()
    val time = Instant.parse("2026-11-01T10:00:00Z").toEpochMilli()
    fun backup(id: String): Path = root.resolve("$id.spwstats.gz").also { path ->
        val track = TrackMeta(id, id, "", "", "", 120_000)
        val event = ListeningEvent(id, track, listOf(ListeningSpan(time, 90_000)),
            libraryId = "ad2d18b0-50a5-4c78-95f0-e52bcbab3941")
        BackupCodec.writeAtomic(path, BackupBundle(listOf(event)))
    }
    fun importedIds() = BackupService.importedBundle().events.map { it.id }.toSet()

    val first = backup("first")
    val second = backup("second")
    val session = StatsSnapshotSession(read = { StatsData.empty() }, preferences = { DisplayPreferences() })
    check(session.undoLastImport { error("empty stack must skip confirmation") } == UndoResult.Empty)
    BackupService.importFile(first)
    check(session.undoLastImport { false } == UndoResult.Cancelled)
    check(importedIds() == setOf("first"))
    val conflict = runCatching {
        session.undoLastImport {
            BackupService.importFile(second)
            true
        }
    }.exceptionOrNull()
    check(conflict is IllegalStateException && conflict.message == "导入记录已变化，请重新选择撤销")
    check(importedIds() == setOf("first", "second"))

    StatsSnapshots.start(session, initialize = {}, preloadAfter = CompletableDeferred())
    try {
        val confirming = CompletableDeferred<Unit>()
        val confirmationClosed = CompletableDeferred<Unit>()
        val undo = CoroutineScope(session.pageActions + Dispatchers.Default).launch {
            session.undoLastImport {
                try {
                    confirming.complete(Unit)
                    awaitCancellation()
                } finally {
                    confirmationClosed.complete(Unit)
                }
            }
        }
        confirming.await()
        StatsSnapshots.stop()
        undo.join()
        check(undo.isCancelled && confirmationClosed.isCompleted)
        check(importedIds() == setOf("first", "second"))
    } finally {
        StatsSnapshots.stop()
    }

    val nextSession = StatsSnapshotSession(read = { StatsData.empty() }, preferences = { DisplayPreferences() })
    nextSession.load()
    check(nextSession.latest != null)
    check(nextSession.undoLastImport { true } == UndoResult.Undone)
    check(importedIds() == setOf("first") && nextSession.latest == null)
    check(nextSession.undoLastImport { true } == UndoResult.Undone)
    check(importedIds().isEmpty())
    check(nextSession.undoLastImport { error("exhausted stack must skip confirmation") } == UndoResult.Empty)
}
