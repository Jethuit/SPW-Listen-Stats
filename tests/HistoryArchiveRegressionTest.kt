import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.data.*
import com.jethuit.spw.listenstats.data.HistoryArchive.Kind
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun main(args: Array<String>) {
    val base = Files.createDirectories(Path.of(args.single())).toRealPath()
    val workshop = base.resolve("workshop")
    PluginState.pluginPath = workshop.resolve("plugins/listenstats").toString()
    PluginState.pluginVersion = "1.0.2-dev.8"
    val data = Files.createDirectories(DataFiles.directory())
    val destination = Files.createDirectory(base.resolve("用户归档"))
    val live = Files.writeString(data.resolve("live-sessions.json"), "legacy")
    val imported = Files.writeString(data.resolve("imported.json"), "legacy import")
    val manual = Files.writeString(data.resolve("private.spwstats.gz"), "manual backup")
    val db = LocalStatsDb.databasePath()
    fun plan(kind: Kind) = HistoryArchive.inspect(kind) {}
    try {
        check(plan(Kind.Data).items.isEmpty() && Files.notExists(db))
        LocalStatsDb.rollupEpoch(data)
        check(plan(Kind.Data).items.isEmpty())
        LocalStatsDb.migrateLiveJson(data, DataFiles.sourceId(), emptyList())
        val backups = Files.createDirectories(data.resolve("migration-backups"))
        val old = Files.writeString(backups.resolve("listen-stats-v3-${UUID.randomUUID()}.db"), "old copy")
        val busy = Files.writeString(backups.resolve("listen-stats-v5-${UUID.randomUUID()}.db"), "busy")
        Files.writeString(busy.resolveSibling("${busy.fileName}-wal"), "WAL")
        val other = Files.writeString(backups.resolve("other.db"), "user file")
        val oldStart = Files.writeString(data.resolve("statistics-start.txt.bak"), "1234567890123")
        check(StatisticsStart.inspect() == null)
        val first = plan(Kind.Data)
        check(first.items.map { workshop.resolve(it.relative) }.toSet() == setOf(old, live, oldStart))
        check(runCatching { first.destination(data) }.isFailure)
        val target = first.destination(destination)
        Files.writeString(live, "edited")
        check(runCatching { HistoryArchive.archive(first, target, {}) }.isFailure)
        check(Files.notExists(target) && Files.exists(old) && Files.exists(live))

        val second = plan(Kind.Data)
        val cancelled = runCatching {
            HistoryArchive.archive(second, target, {
                if (Files.list(destination).use { it.findAny().isPresent }) throw CancellationException()
            })
        }
        check(cancelled.exceptionOrNull() is CancellationException)
        check(Files.list(destination).use { it.findAny().isEmpty })
        check(Files.exists(old) && Files.exists(live))
        val result = HistoryArchive.archive(second, target, {})
        check(result.removed == 3 && result.bytes == second.size)
        check(Files.readString(target.resolve(workshop.relativize(live))) == "edited")
        check(Files.readString(target.resolve(workshop.relativize(old))) == "old copy")
        check(Files.notExists(old) && Files.notExists(live) && Files.notExists(oldStart))
        check(Files.readString(target.resolve(workshop.relativize(oldStart))) == "1234567890123")
        check(listOf(imported, manual, db, busy, other).all { Files.exists(it) })
        println("PASS migration markers, protected files, stale confirmation, cancellation and verified archive")

        Files.delete(other)
        Files.delete(busy.resolveSibling("${busy.fileName}-wal"))
        val remaining = plan(Kind.Data)
        check(remaining.items.single().relative.fileName == busy.fileName)
        HistoryArchive.archive(remaining, remaining.destination(destination), {})
        check(Files.notExists(backups))

        fun install(number: Int, version: String, id: String = PluginState.pluginId, tagged: String = version): Path {
            val folder = Files.createDirectories(workshop.resolve("update-$number"))
            val file = folder.resolve("SPW-Stats-v$version.spmod")
            ZipOutputStream(Files.newOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("classes/META-INF/MANIFEST.MF"))
                zip.write(("Manifest-Version: 1.0\r\nPlugin-Id: $id\r\nPlugin-Version: $tagged\r\n" +
                    "Plugin-Class: com.jethuit.spw.listenstats.MainPlugin\r\n\r\n").toByteArray())
            }
            return file
        }
        val eligible = install(1, "0.4.2-dev.11")
        val excluded = listOf(install(2, "1.0.2-dev.8"), install(3, "1.0.2-dev.12"),
            install(4, "0.1.0", id = "other"), install(5, "0.2.0", tagged = "0.3.0"), install(6, "0.4.0"))
        Files.createDirectory(excluded.last().parent.resolve("previous"))
        val packages = plan(Kind.Packages)
        val relative = packages.items.single().relative
        check(workshop.resolve(relative) == eligible)
        val badTarget = packages.destination(destination)
        val retained = HistoryArchive.archive(packages, badTarget, {}, {
            Files.writeString(badTarget.resolve(relative), "changed")
        })
        check(retained.removed == 0 && Files.exists(eligible))
        val actualTarget = packages.destination(destination)
        val bytes = Files.readAllBytes(eligible)
        check(HistoryArchive.archive(packages, actualTarget, {}).removed == 1)
        check(bytes.contentEquals(Files.readAllBytes(actualTarget.resolve(relative))))
        check(Files.notExists(eligible) && excluded.all { Files.exists(it) })
        println("PASS separate package archive, version and manifest checks, rollback exclusion and copy tampering")
    } finally {
        LocalStatsDb.close()
    }
}
