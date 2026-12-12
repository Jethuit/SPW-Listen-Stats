package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.updates.PluginVersion
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.jar.Manifest
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException

/** Archive only explicitly recognized files. Paths in the archive are relative to workshop. */
internal object HistoryArchive {
    enum class Kind(val title: String, val label: String, val notice: String) {
        Data("归档旧数据", "旧数据", "当前统计、设置和手动导出的备份会保留。旧副本含听歌记录，请选择可信的文件夹。"),
        Packages("归档旧安装包", "旧安装包", "保留当前版本。SPW 可能需要这些安装包回滚，更新或回滚期间请取消。")
    }

    data class Item(
        val relative: Path, val size: Long, val modified: FileTime, val key: Any?, val checksum: String
    )

    data class Plan(val kind: Kind, val workshop: Path, val items: List<Item>) {
        val size = items.sumOf { it.size }
        fun destination(parent: Path): Path {
            val folder = parent.toRealPath()
            require(Files.isDirectory(folder) && !folder.startsWith(workshop)) {
                "请选择 SPW 的 workshop 目录以外的文件夹，建议使用其他盘。"
            }
            return folder.resolve("听歌统计-${kind.label}-${LocalDate.now()}-${UUID.randomUUID().toString().take(8)}")
        }

        fun preview(target: Path) = buildString {
            appendLine("共 ${items.size} 个文件，${formatSize(size)}。全部复制并通过 SHA-256 校验后，才会移除原件。")
            appendLine(kind.notice)
            appendLine()
            appendLine("归档到 $target")
            appendLine("原件位于 $workshop")
            appendLine()
            for (item in items) appendLine("${item.relative}  （${formatSize(item.size)}）")
        }
    }

    data class Result(val removed: Int, val bytes: Long)

    private val updateDirectory = Regex("update-[0-9]+")
    private val oldDatabase = Regex("listen-stats-v([0-9]+)-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}[.]db")

    fun formatSize(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format(Locale.ROOT, "%.2f MiB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes B"
    }

    fun inspect(kind: Kind, checkActive: () -> Unit): Plan {
        checkActive()
        val directory = DataFiles.directory().toAbsolutePath().normalize()
        val workshop = directory.parent.parent.toRealPath()
        val data = workshop.resolve("data").resolve(directory.fileName)
        val candidates = when (kind) {
            Kind.Data -> dataFiles(data)
            Kind.Packages -> oldPackages(workshop)
        }
        val items = candidates.sorted().map { path ->
            checkActive()
            val info = attributes(path)
            Item(workshop.relativize(path), info.size(), info.lastModifiedTime(), info.fileKey(), digest(path, checkActive))
        }
        return Plan(kind, workshop, items)
    }

    private fun dataFiles(data: Path): List<Path> = buildList {
        if (!regular(LocalStatsDb.databasePath(data))) return@buildList
        for (name in LocalStatsDb.migratedFiles(data)) {
            val file = data.resolve(name)
            if (regular(file)) add(file)
        }
        val oldStart = data.resolve("statistics-start.txt.bak")
        if (regular(oldStart)) add(oldStart)
        val folder = data.resolve(LocalStatsDb.MIGRATION_FOLDER)
        if (!plainDirectory(folder)) return@buildList
        Files.newDirectoryStream(folder).use { entries ->
            for (file in entries) {
                val name = file.fileName.toString()
                val match = oldDatabase.matchEntire(name) ?: continue
                val version = match.groupValues[1].toIntOrNull() ?: continue
                if (version >= LocalStatsDb.SCHEMA_VERSION || !regular(file)) continue
                if (standalone(file)) add(file)
            }
        }
    }

    fun removeEmptyBackupFolder() {
        val folder = DataFiles.directory().toAbsolutePath().normalize().resolve(LocalStatsDb.MIGRATION_FOLDER)
        try {
            if (plainDirectory(folder)) Files.deleteIfExists(folder)
        } catch (_: java.nio.file.DirectoryNotEmptyException) {
            // Backups remain until the user archives them.
        } catch (failure: IOException) {
            PluginLog.error("retained migration backup folder", failure)
        }
    }

    private fun standalone(file: Path) = listOf("-wal", "-shm", "-journal").all { suffix ->
        Files.notExists(file.resolveSibling(file.fileName.toString() + suffix), NOFOLLOW_LINKS)
    }

    private fun oldPackages(workshop: Path): List<Path> = buildList {
        val current = checkNotNull(PluginVersion.parse(PluginState.pluginVersion)) { "无法识别当前插件版本" }
        Files.newDirectoryStream(workshop, "update-*").use { folders ->
            for (folder in folders) {
                if (!updateDirectory.matches(folder.fileName.toString()) || !plainDirectory(folder)) continue
                // A previous/ directory or any other item can mean a pending host update.
                val file = Files.newDirectoryStream(folder).use { it.singleOrNull() } ?: continue
                val name = file.fileName.toString()
                if (!name.startsWith("SPW-Stats-v") || !name.endsWith(".spmod") || !regular(file)) continue
                val version = name.removePrefix("SPW-Stats-v").removeSuffix(".spmod")
                val parsed = PluginVersion.parse(version) ?: continue
                if (parsed < current && matchesPlugin(file, version)) add(file)
            }
        }
    }

    private fun matchesPlugin(path: Path, version: String): Boolean = try {
        ZipFile(path.toFile()).use { archive ->
            val entry = archive.getEntry("classes/META-INF/MANIFEST.MF") ?: return@use false
            if (entry.size !in 1L..65_536L) return@use false
            val bytes = archive.getInputStream(entry).use { it.readNBytes(65_537) }
            if (bytes.size.toLong() != entry.size) return@use false
            val fields = Manifest(bytes.inputStream()).mainAttributes
            fields.getValue("Plugin-Id") == PluginState.pluginId &&
                fields.getValue("Plugin-Class") == "com.jethuit.spw.listenstats.MainPlugin" &&
                fields.getValue("Plugin-Version") == version
        }
    } catch (_: IOException) {
        false
    }

    private fun plainDirectory(path: Path) = Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path
    private fun regular(path: Path) = Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path
    private fun attributes(path: Path) = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    private fun digest(path: Path, checkActive: () -> Unit): String {
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return HexFormat.of().formatHex(hash.digest())
    }

    private fun unchanged(file: Path, item: Item): Boolean {
        if (!regular(file)) return false
        val info = attributes(file)
        return info.size() == item.size && info.lastModifiedTime() == item.modified && info.fileKey() == item.key
    }

    fun archive(
        plan: Plan, target: Path, checkActive: () -> Unit, beforeRemoval: () -> Unit = checkActive
    ): Result {
        require(plan.items.isNotEmpty())
        checkActive()
        require(target.parent.toRealPath() == target.parent && !target.startsWith(plan.workshop)) {
            "归档位置已变化，请重新选择文件夹。"
        }
        check(inspect(plan.kind, checkActive) == plan) { "待归档文件已变化，请重新选择。" }
        check(Files.notExists(target, NOFOLLOW_LINKS)) { "归档目录已存在，请重新选择。" }
        val staging = Files.createTempDirectory(target.parent, ".spw-archive-")
        val created = mutableListOf<Path>()
        try {
            for (item in plan.items) {
                checkActive()
                val source = plan.workshop.resolve(item.relative)
                val copy = staging.resolve(item.relative)
                Files.createDirectories(copy.parent)
                check(plainDirectory(copy.parent) && unchanged(source, item)) { "文件已变化，请重新选择。" }
                FileChannel.open(source, READ, NOFOLLOW_LINKS).use { input ->
                    FileChannel.open(copy, WRITE, CREATE_NEW).use { output ->
                        created.add(copy)
                        val buffer = ByteBuffer.allocate(65536)
                        while (input.read(buffer) >= 0) {
                            checkActive()
                            buffer.flip()
                            while (buffer.hasRemaining()) output.write(buffer)
                            buffer.clear()
                        }
                        output.force(true)
                    }
                }
                check(regular(copy) && Files.size(copy) == item.size && digest(copy, checkActive) == item.checksum) {
                    "副本校验失败：${item.relative}"
                }
            }
            checkActive()
            Files.move(staging, target)
        } catch (failure: Exception) {
            // Only touch the files we just created. Never recursively remove a selected folder.
            for (copy in created) {
                runCatching { if (regular(copy)) Files.delete(copy) }
            }
            val folders = plan.items.flatMap { item ->
                generateSequence(staging.resolve(item.relative).parent) { if (it == staging) null else it.parent }.toList()
            }
            for (folder in folders.distinct().sortedByDescending { it.nameCount }) {
                runCatching { if (plainDirectory(folder)) Files.delete(folder) }
            }
            if (failure is CancellationException) throw failure
            val leftover = if (Files.exists(staging)) "临时目录：$staging" else ""
            throw IOException("归档未完成，原件已保留。$leftover\n${failure.message}", failure)
        }

        var removed = 0
        var bytes = 0L
        for (item in plan.items) {
            checkActive()
            val source = plan.workshop.resolve(item.relative)
            val copy = target.resolve(item.relative)
            try {
                beforeRemoval()
                if (!unchanged(source, item) || !regular(copy)) continue
                if (plan.kind == Kind.Packages && Files.newDirectoryStream(source.parent).use { it.singleOrNull() } != source) continue
                if (item.relative.toString().endsWith(".db") && !standalone(source)) continue
                if (digest(source, checkActive) != item.checksum || digest(copy, checkActive) != item.checksum) continue
                checkActive()
                if (!unchanged(source, item) || !regular(copy)) continue
                Files.delete(source)
                removed++
                bytes += item.size
            } catch (failure: IOException) {
                PluginLog.error("archive retained original ${item.relative}", failure)
            }
        }
        if (plan.kind == Kind.Data) removeEmptyBackupFolder()
        return Result(removed, bytes)
    }
}
