package com.jethuit.spw.listenstats

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.time.Instant

/** Small file logger because the packaged SPW launcher has no visible console. */
object PluginLog {
    private const val MAX_LOG_BYTES = 1L * 1024L * 1024L
    private const val ROTATED_LOGS = 3
    private var migratedDirectory: File? = null

    private fun moveLegacyLogs(directory: File) {
        if (migratedDirectory == directory) return
        for (index in 0..ROTATED_LOGS) {
            val name = if (index == 0) "status.log" else "status.log.$index"
            val old = directory.parentFile.resolve(name).toPath()
            if (!Files.isRegularFile(old, NOFOLLOW_LINKS)) continue
            runCatching { Files.move(old, directory.resolve(name).toPath()) }
                .onFailure { println("[ListenStats] WARN retained previous $name") }
        }
        migratedDirectory = directory
    }

    private fun logFile(): File {
        runCatching { com.jethuit.spw.listenstats.data.DataFiles.directory().toFile() }
            .getOrNull()?.resolve("logs")?.let { logs ->
                if (logs.isDirectory || logs.mkdirs()) {
                    moveLegacyLogs(logs)
                    return logs.resolve("status.log")
                }
            }
        val temp = File(System.getProperty("java.io.tmpdir"))
        val fallback = temp.resolve("spw-listen-stats")
        return File(if (fallback.isDirectory || fallback.mkdirs()) fallback else temp, "status.log")
    }

    fun info(message: String) {
        write("INFO", message, null)
    }

    fun error(message: String, failure: Throwable? = null) {
        write("ERROR", message, failure)
    }

    fun diagnostics(message: String): File? = write("DIAGNOSTICS", message, null)

    @Synchronized private fun write(level: String, message: String, failure: Throwable?): File? {
        var written: File? = null
        try {
            val file = logFile()
            rotateIfNeeded(file)
            file.appendText("${Instant.now()} $level $message\n")
            if (failure != null) {
                file.appendText(failure.stackTraceToString() + "\n")
            }
            written = file
        } catch (ignored: Throwable) {
            // Logging must never break playback.
        }
        println("[ListenStats] $level $message")
        failure?.printStackTrace()
        return written
    }

    private fun rotateIfNeeded(file: File) {
        if (!file.isFile || file.length() < MAX_LOG_BYTES) return
        for (index in ROTATED_LOGS downTo 1) {
            val source = if (index == 1) file else File(file.parentFile, "${file.name}.${index - 1}")
            val target = File(file.parentFile, "${file.name}.$index")
            if (target.exists()) target.delete()
            if (source.exists() && !source.renameTo(target)) {
                println("[ListenStats] WARN log rotation failed source=${source.name} target=${target.name}")
            }
        }
    }
}

