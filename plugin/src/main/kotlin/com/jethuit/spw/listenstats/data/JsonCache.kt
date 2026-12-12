package com.jethuit.spw.listenstats.data

import com.jethuit.spw.listenstats.PluginLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The plugin shares its SQLite store. Offline discovery and update demos can supply an isolated file. */
internal class JsonCache private constructor(private val key: String, private val legacyName: String, private val file: Path?) {
    companion object {
        fun hostTargets(file: Path? = null) = JsonCache("host_targets_v1", "host-targets-v1.json", file)
        fun updates(file: Path? = null) = JsonCache("update_check", "update-check.json", file)
    }

    private val directory = DataFiles.directory()

    fun migrateIfPresent() {
        if (Files.isRegularFile(directory.resolve(legacyName), NOFOLLOW_LINKS)) {
            runCatching { read() }.onFailure { PluginLog.error("cache migration deferred for $legacyName", it) }
        }
    }

    fun read(): String? {
        if (file != null) return readFile(file)
        val stored = LocalStatsDb.readMeta(directory, key)
        val legacy = directory.resolve(legacyName)
        if (!Files.isRegularFile(legacy, NOFOLLOW_LINKS)) return stored
        var result = stored
        runCatching {
            val text = checkNotNull(readFile(legacy))
            Json.parseToJsonElement(text).jsonObject
            if (stored == null) {
                result = text
                LocalStatsDb.saveMeta(directory, key, text)
            }
            if (result == text && readFile(legacy) == text) Files.delete(legacy)
        }.onFailure { PluginLog.error("retained legacy cache $legacyName", it) }
        return result
    }

    private fun readFile(path: Path): String? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        check(Files.size(path) <= 128 * 1024) { "Cache too large" }
        return Files.readString(path)
    }

    fun save(text: String) {
        if (file == null) LocalStatsDb.saveMeta(directory, key, text)
        else DataFiles.writeAtomic(file, text)
    }
}
