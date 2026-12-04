package com.jethuit.spw.listenstats.data

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.jethuit.spw.listenstats.PluginLog
import com.jethuit.spw.listenstats.PluginSession
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Decode covers on the IO side into the exact square thumbnail the row draws.
 * The Skia image returned by [Image.makeFromEncoded] is lazy, so drawing into a
 * raster surface is what forces the decode off the UI thread.
 */
internal class CoverCache(private val scope: CoroutineScope) : AutoCloseable {
    private data class Thumb(val bitmap: ImageBitmap, val bytes: Long)
    private class Request(val result: Deferred<ImageBitmap?>, var waiters: Int = 1)
    private data class FetchResult(val bitmap: ImageBitmap?, val retryMs: Long)

    private val stateLock = Any()
    private val cache = object : LinkedHashMap<String, Thumb>(16, 0.75f, true) {}
    private var cacheBytes = 0L
    private companion object {
        const val MAX_CACHE_BYTES = 12L * 1024L * 1024L
        const val FAILURE_COOLDOWN_MS = 30_000L
        // Three lanes made the 25-row page wait up to ~390 ms while the API/decode
        // themselves were mostly under 50 ms. Four is a measured, bounded increase.
        const val MAX_PARALLEL_DECODES = 4
    }

    private val failedUntil = LinkedHashMap<String, Long>()
    fun retryDelayMillis(trackId: String): Long = synchronized(stateLock) {
        failedUntil[trackId]?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceAtLeast(1) }
            ?: FAILURE_COOLDOWN_MS
    }
    private val inflight = HashMap<String, Request>()
    private var closed = false
    private val decodeSemaphore = Semaphore(MAX_PARALLEL_DECODES)

    suspend fun load(trackId: String, targetPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!CoverStore.canLoad(trackId)) return@withContext null
        val size = targetPx.coerceIn(16, 256)
        val key = "$trackId@$size"
        val request = synchronized(stateLock) {
            if (closed) return@withContext null
            cache[key]?.let {
                CoverDiagnostics.log("cover cache=hit track=$trackId px=$size")
                return@withContext it.bitmap
            }
            val failed = failedUntil[trackId]
            if (failed != null && System.nanoTime() < failed) {
                CoverDiagnostics.log("cover cache=cooldown track=$trackId px=$size")
                return@withContext null
            }
            inflight[key]?.let {
                it.waiters++
                CoverDiagnostics.log("cover cache=joined track=$trackId px=$size")
                return@synchronized it
            }

            // Rows share a store-owned fetch; the last departing waiter cancels
            // it so rapid pagination cannot leave obsolete requests queued.
            lateinit var created: Request
            val result = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val result = fetchAndDecode(trackId, size, System.nanoTime())
                coroutineContext.ensureActive()
                synchronized(stateLock) {
                    if (inflight[key] === created) {
                        if (result.bitmap != null) {
                            cachePut(key, result.bitmap)
                            failedUntil.remove(trackId)
                        } else {
                            failedUntil[trackId] = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(result.retryMs)
                            while (failedUntil.size > 512) failedUntil.remove(failedUntil.keys.first())
                        }
                    }
                }
                result.bitmap
            }
            created = Request(result)
            inflight[key] = created
            result.invokeOnCompletion {
                synchronized(stateLock) {
                    if (inflight[key] === created) inflight.remove(key)
                }
            }
            created
        }
        request.result.start()
        try {
            request.result.await()
        } finally {
            synchronized(stateLock) {
                request.waiters--
                if (request.waiters == 0 && inflight[key] === request) {
                    inflight.remove(key)
                    request.result.cancel()
                }
            }
        }
    }

    fun clear() = discard(closing = false)

    override fun close() = discard(closing = true)

    private fun discard(closing: Boolean) {
        val requests = synchronized(stateLock) {
            closed = closed || closing
            cache.clear()
            cacheBytes = 0L
            failedUntil.clear()
            inflight.values.toList().also { inflight.clear() }
        }
        requests.forEach { it.result.cancel() }
    }

    private suspend fun fetchAndDecode(trackId: String, size: Int, requestStart: Long): FetchResult {
        val waitStart = System.nanoTime()
        var waitMs = 0L
        var apiMs = 0L
        var decodeMs = 0L
        var bytes: ByteArray? = null
        var result: ImageBitmap? = null
        var acquired = false
        var retryMs = FAILURE_COOLDOWN_MS
        try {
            decodeSemaphore.acquire()
            acquired = true
            coroutineContext.ensureActive()
            waitMs = (System.nanoTime() - waitStart) / 1_000_000
            val apiStart = System.nanoTime()
            bytes = runInterruptible {
                WorkshopApi.library.getCoverById(trackId)
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS)
            }
            apiMs = (System.nanoTime() - apiStart) / 1_000_000
            val coverBytes = bytes
            // A successful empty result is more stable than an IO/API failure,
            // but not permanent: tags or library permissions can change later.
            if (coverBytes == null || coverBytes.isEmpty()) retryMs = 5 * 60_000L
            if (coverBytes != null && coverBytes.isNotEmpty()) {
                coroutineContext.ensureActive()
                val decodeStart = System.nanoTime()
                result = decodeThumbnail(coverBytes, size)
                decodeMs = (System.nanoTime() - decodeStart) / 1_000_000
            }
        } catch (failure: Throwable) {
            // A canceled API future does not imply that this request's coroutine
            // was canceled. Only propagate our own cancellation; otherwise the
            // null result follows the normal cooldown and row retry path.
            coroutineContext.ensureActive()
        } finally {
            if (acquired) decodeSemaphore.release()
            val totalMs = (System.nanoTime() - requestStart) / 1_000_000
            CoverDiagnostics.log(
                "cover cache=miss track=$trackId px=$size wait_ms=$waitMs api_ms=$apiMs decode_ms=$decodeMs total_ms=$totalMs bytes=${bytes?.size ?: 0}"
            )
        }
        return FetchResult(result, retryMs)
    }

    private suspend fun decodeThumbnail(bytes: ByteArray, size: Int): ImageBitmap? {
        var current: Image? = null
        return try {
            val decoded = Image.makeFromEncoded(bytes)
            current = decoded
            val sourceWidth = decoded.width
            val sourceHeight = decoded.height
            if (sourceWidth <= 0 || sourceHeight <= 0) return null
            val side = minOf(sourceWidth, sourceHeight).toFloat()
            var bounds = Rect.makeXYWH((sourceWidth - side) / 2f, (sourceHeight - side) / 2f, side, side)
            var reductions = 0
            // A single bilinear/cubic sample misses most source pixels at large
            // reductions. Average in roughly 2:1 steps before the final resize.
            while (bounds.width > size * 2f) {
                coroutineContext.ensureActive()
                val nextSize = kotlin.math.ceil(bounds.width / 2.0).toInt()
                val previous = checkNotNull(current)
                current = resize(previous, bounds, nextSize, SamplingMode.LINEAR)
                previous.close()
                bounds = Rect.makeWH(nextSize.toFloat(), nextSize.toFloat())
                reductions++
            }
            coroutineContext.ensureActive()
            // Mitchell balances detail and smoothness. Exact-size covers bypass
            // cubic filtering so already correctly sized artwork stays unchanged.
            val sampling = if (bounds.width == size.toFloat()) SamplingMode.LINEAR else SamplingMode.MITCHELL
            val thumbnail = resize(checkNotNull(current), bounds, size, sampling)
            try {
                CoverDiagnostics.log("cover resample source=${sourceWidth}x${sourceHeight} px=$size reductions=$reductions")
                thumbnail.toComposeImageBitmap()
            } catch (failure: Throwable) {
                thumbnail.close()
                throw failure
            }
        } catch (failure: Throwable) {
            coroutineContext.ensureActive()
            PluginLog.error("decoding cover thumbnail failed", failure)
            null
        } finally {
            current?.close()
        }
    }

    private fun resize(source: Image, bounds: Rect, size: Int, sampling: SamplingMode): Image =
        Surface.makeRasterN32Premul(size, size).use { raster ->
            raster.canvas.clear(0)
            raster.canvas.drawImageRect(source, bounds, Rect.makeWH(size.toFloat(), size.toFloat()), sampling, null, true)
            raster.makeImageSnapshot()
        }

    // Caller holds stateLock, including the request identity check before committing.
    private fun cachePut(key: String, bitmap: ImageBitmap) {
        val bytes = bitmap.width.toLong() * bitmap.height.toLong() * 4L
        cache.remove(key)?.let { cacheBytes -= it.bytes }
        cache[key] = Thumb(bitmap, bytes)
        cacheBytes += bytes
        val iterator = cache.entries.iterator()
        while (cacheBytes > MAX_CACHE_BYTES && iterator.hasNext()) {
            val entry = iterator.next()
            cacheBytes -= entry.value.bytes
            iterator.remove()
        }
    }
}

object CoverStore {
    private val foreignId = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}:")
    private var standalone: CoverCache? = null

    fun canLoad(trackId: String): Boolean = !foreignId.containsMatchIn(trackId)

    internal fun currentCache(): CoverCache = PluginSession.current?.covers ?: synchronized(this) {
        standalone ?: CoverCache(CoroutineScope(SupervisorJob() + Dispatchers.IO)).also { standalone = it }
    }

    suspend fun load(trackId: String, targetPx: Int): ImageBitmap? = currentCache().load(trackId, targetPx)

    fun retryDelayMillis(trackId: String): Long = currentCache().retryDelayMillis(trackId)

    fun clear() {
        val active = PluginSession.current?.covers
        if (active != null) active.clear()
        else synchronized(this) { standalone?.clear() }
    }
}

object CoverDiagnostics {
    val enabled: Boolean = System.getProperty("spw.listenstats.coverDiagnostics") == "true"

    fun log(message: String) {
        if (enabled) PluginLog.info(message)
    }

    fun display(trackId: String, targetPx: Int, elapsedMs: Long, shown: Boolean) {
        log("cover cache=ui track=$trackId px=$targetPx ui_ms=$elapsedMs shown=$shown")
    }
}
