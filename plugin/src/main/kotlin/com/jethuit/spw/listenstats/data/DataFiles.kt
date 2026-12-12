package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginState
import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.Prefs
import kotlinx.serialization.json.*
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

object DataFiles {
    private var identity: Pair<Path, String>? = null

    fun directory(): Path {
        val root = PluginState.pluginPath?.let { Path.of(it).parent?.parent?.parent }
            ?: Path.of(System.getenv("APPDATA") ?: System.getProperty("java.io.tmpdir"))
                .resolve("Salt Player for Windows")
        return root.resolve("workshop/data").resolve(PluginState.pluginId)
    }

    @Synchronized internal fun initializeIdentity() {
        identity = null
        sourceId()
    }

    /** Installation identity scopes host database IDs. Resolve it once per storage session. */
    @Synchronized fun sourceId(directory: Path = directory()): String {
        PerformanceProbe.mark("DataFiles.sourceId")
        val dir = directory.toAbsolutePath().normalize()
        identity?.let { if (it.first == dir) return it.second }
        val legacy = listOf(dir.resolve("source-id.txt"), dir.resolve("source-id.backup.txt"))
        fun readId(file: Path) = runCatching {
            if (Files.isRegularFile(file, NOFOLLOW_LINKS)) validId(Files.readString(file).trim()) else null
        }.getOrNull()
        val stored = runCatching { LocalStatsDb.readMeta(dir, LocalStatsDb.META_SOURCE_ID)?.let(::validId) }
        val backup = Prefs.sourceIdBackup(dir)?.let(::validId)
        val id = stored.getOrNull() ?: backup ?: legacy.firstNotNullOfOrNull(::readId)
            ?: recoverLocalSource(dir) ?: UUID.randomUUID().toString()
        identity = dir to id
        // Never replace an unreadable database or remove the last independent copy.
        if (stored.isFailure) {
            PluginLog.error("source identity database unavailable", stored.exceptionOrNull())
            return id
        }
        runCatching {
            if (stored.getOrNull() != id) LocalStatsDb.saveMeta(dir, LocalStatsDb.META_SOURCE_ID, id)
            if (backup == id || Prefs.sourceIdBackup(dir, id) == id) {
                for (file in legacy) if (readId(file) == id) Files.deleteIfExists(file)
            }
        }.onFailure { PluginLog.error("source identity migration incomplete", it) }
        return id
    }

    private fun validId(text: String): String? = runCatching {
        UUID.fromString(text).toString().takeIf { it.equals(text, ignoreCase = true) }
    }.getOrNull()

    private fun recoverLocalSource(directory: Path): String? =
        LocalStatsDb.recoverLocalSource(directory) ?: runCatching {
            // Read only this installation's legacy live store, never infer identity from foreign imports.
            val root = Json.parseToJsonElement(Files.readString(directory.resolve("live-sessions.json"))).jsonObject
            root["sourceId"]?.jsonPrimitive?.contentOrNull?.let { validId(it) } ?: root["sessions"]?.jsonArray
                ?.mapNotNull { item ->
                    item.jsonObject["hostId"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("host:") }?.removePrefix("host:")
                        ?.substringBefore(':')?.let { validId(it) }
                }?.distinct()?.singleOrNull()
        }.getOrNull()

    fun writeAtomic(target: Path, text: String) {
        Files.createDirectories(target.toAbsolutePath().parent)
        val temporary = Files.createTempFile(target.toAbsolutePath().parent, ".listen-stats-", ".tmp")
        try {
            Files.writeString(temporary, text)
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { Files.deleteIfExists(temporary) }
    }
}
