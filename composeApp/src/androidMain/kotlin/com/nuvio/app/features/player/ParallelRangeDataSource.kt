package com.nuvio.app.features.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Media3 [DataSource] that accelerates HTTP(S) VOD playback by downloading upcoming byte ranges
 * across multiple simultaneous OkHttp connections ([parallelConnections] × [chunkSizeBytes]).
 *
 * Automatically probes `Range: bytes=0-0`; if the upstream server doesn't support `206` byte
 * ranges, is non-HTTP(S), or is smaller than one chunk, transparently delegates to [fallbackFactory].
 */
@UnstableApi
internal class ParallelRangeDataSource(
    private val client: OkHttpClient,
    private val fallbackFactory: DataSource.Factory,
    private val defaultHeaders: Map<String, String>,
    private val parallelConnections: Int,
    private val chunkSizeBytes: Long,
) : DataSource {

    class Factory(
        private val client: OkHttpClient,
        private val fallbackFactory: DataSource.Factory,
        private val defaultHeaders: Map<String, String>,
        private val parallelConnections: Int,
        private val chunkSizeKb: Int,
    ) : DataSource.Factory {
        private val connections = parallelConnections.coerceIn(2, 12)
        private val chunkBytes = chunkSizeKb.coerceIn(512, 16_384).toLong() * 1024L

        override fun createDataSource(): DataSource = ParallelRangeDataSource(
            client = client,
            fallbackFactory = fallbackFactory,
            defaultHeaders = defaultHeaders,
            parallelConnections = connections,
            chunkSizeBytes = chunkBytes,
        )
    }

    private class ChunkSlot(
        val index: Long,
        val startOffset: Long,
        val endOffset: Long,
    ) {
        val lock = Object()
        val buffer = ByteArrayOutputStream()
        @Volatile var bytesAvailable: Int = 0
        @Volatile var complete: Boolean = false
        @Volatile var failed: Throwable? = null
        @Volatile var cancelled: Boolean = false
        @Volatile var call: Call? = null
        private var cachedBytes: ByteArray? = null

        fun append(data: ByteArray, length: Int) {
            synchronized(lock) {
                if (cancelled) return
                buffer.write(data, 0, length)
                bytesAvailable = buffer.size()
                cachedBytes = null
                lock.notifyAll()
            }
        }

        fun markComplete() {
            synchronized(lock) {
                complete = true
                lock.notifyAll()
            }
        }

        fun markFailed(error: Throwable) {
            synchronized(lock) {
                failed = error
                lock.notifyAll()
            }
        }

        fun cancel() {
            val activeCall: Call?
            synchronized(lock) {
                cancelled = true
                activeCall = call
                call = null
                lock.notifyAll()
            }
            activeCall?.cancel()
        }

        fun readAt(offsetInChunk: Int, dest: ByteArray, destOffset: Int, maxLen: Int): Int {
            synchronized(lock) {
                while (true) {
                    if (cancelled) throw InterruptedIOException("Parallel chunk cancelled")
                    val avail = bytesAvailable - offsetInChunk
                    if (avail > 0) {
                        val bytes = cachedBytes ?: buffer.toByteArray().also { cachedBytes = it }
                        val toCopy = min(avail, maxLen)
                        System.arraycopy(bytes, offsetInChunk, dest, destOffset, toCopy)
                        return toCopy
                    }
                    failed?.let { err ->
                        throw (err as? IOException) ?: IOException("Parallel chunk failed", err)
                    }
                    if (complete) return C.RESULT_END_OF_INPUT
                    try {
                        lock.wait(250L)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Parallel chunk wait interrupted")
                    }
                }
            }
        }
    }

    private val transferListeners = mutableListOf<TransferListener>()
    private var delegateFallback: DataSource? = null
    private var activeUri: Uri? = null
    private var resolvedUrl: String? = null
    private var activeHeaders: Map<String, String> = emptyMap()
    private var totalLength: Long = C.LENGTH_UNSET.toLong()
    private var readCursor: Long = 0L
    private var readEndExclusive: Long = 0L
    private var totalChunks: Long = 0L

    private val maxCachedChunks: Int = min(
        max(parallelConnections + 2, 6),
        max(4, (MAX_MEMORY_BUDGET_BYTES / max(chunkSizeBytes, 1L)).toInt()),
    )

    private val closed = AtomicBoolean(false)
    private val chunks = ConcurrentHashMap<Long, ChunkSlot>()
    private var executor: ExecutorService? = null

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners.add(transferListener)
        delegateFallback?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closeInternal()
        closed.set(false)
        activeUri = dataSpec.uri

        val scheme = dataSpec.uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            return openFallback(dataSpec)
        }

        val mergedHeaders = LinkedHashMap<String, String>().apply {
            putAll(defaultHeaders)
            putAll(dataSpec.httpRequestHeaders)
        }
        val probe = probeRangeSupport(dataSpec.uri.toString(), mergedHeaders)
        if (probe == null || probe.totalLength <= chunkSizeBytes) {
            return openFallback(dataSpec)
        }

        val startPos = dataSpec.position.coerceAtLeast(0L)
        if (startPos >= probe.totalLength) {
            throw IOException("Requested position $startPos >= content length ${probe.totalLength}")
        }

        resolvedUrl = probe.finalUrl
        activeHeaders = mergedHeaders
        totalLength = probe.totalLength
        readCursor = startPos
        val requestedLen = dataSpec.length
        readEndExclusive = if (requestedLen == C.LENGTH_UNSET.toLong()) {
            probe.totalLength
        } else {
            min(probe.totalLength, startPos + requestedLen)
        }
        totalChunks = (probe.totalLength + chunkSizeBytes - 1L) / chunkSizeBytes

        val counter = AtomicInteger(0)
        executor = Executors.newFixedThreadPool(parallelConnections) { r ->
            Thread(r, "NuvioParallel-${counter.incrementAndGet()}").apply { isDaemon = true }
        }

        Log.i(
            TAG,
            "Parallel mode active: ${parallelConnections}x${chunkSizeBytes / 1024}KB (total=${probe.totalLength / (1024 * 1024)}MB)",
        )
        transferListeners.forEach { it.onTransferStart(this, dataSpec, true) }
        ensureWindow(readCursor / chunkSizeBytes)
        return readEndExclusive - readCursor
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        delegateFallback?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (readCursor >= readEndExclusive) return C.RESULT_END_OF_INPUT

        val chunkIndex = readCursor / chunkSizeBytes
        val slot = ensureWindow(chunkIndex)
        val chunkOffset = (readCursor - slot.startOffset).toInt()
        val maxRead = min(length.toLong(), min(readEndExclusive - readCursor, slot.endOffset - readCursor + 1L)).toInt()
        val read = slot.readAt(chunkOffset, buffer, offset, maxRead)
        if (read > 0) {
            readCursor += read
        }
        return read
    }

    override fun getUri(): Uri? = delegateFallback?.uri ?: activeUri

    override fun close() {
        closeInternal()
    }

    private fun openFallback(dataSpec: DataSpec): Long {
        val fallback = fallbackFactory.createDataSource()
        transferListeners.forEach { fallback.addTransferListener(it) }
        delegateFallback = fallback
        return fallback.open(dataSpec)
    }

    private fun closeInternal() {
        closed.set(true)
        delegateFallback?.let {
            runCatching { it.close() }
            delegateFallback = null
        }
        val existing = chunks.values.toList()
        chunks.clear()
        existing.forEach { it.cancel() }
        executor?.shutdownNow()
        executor = null
    }

    private fun ensureWindow(currentChunk: Long): ChunkSlot {
        val primary = getOrStartChunk(currentChunk)
        val prefetchEnd = min(totalChunks - 1L, currentChunk + parallelConnections - 1L)
        for (idx in (currentChunk + 1L)..prefetchEnd) {
            getOrStartChunk(idx)
        }
        evictOutsideWindow(currentChunk)
        return primary
    }

    private fun getOrStartChunk(chunkIndex: Long): ChunkSlot {
        val existing = chunks[chunkIndex]
        if (existing != null && existing.failed == null && !existing.cancelled) {
            return existing
        }
        val start = chunkIndex * chunkSizeBytes
        val end = min(totalLength - 1L, start + chunkSizeBytes - 1L)
        val created = ChunkSlot(chunkIndex, start, end)
        val prior = chunks.put(chunkIndex, created)
        prior?.cancel()
        if (!closed.get()) {
            executor?.execute { fetchChunk(created) }
        } else {
            created.cancel()
        }
        return created
    }

    private fun evictOutsideWindow(currentChunk: Long) {
        if (chunks.size <= maxCachedChunks) return
        val keepMin = max(0L, currentChunk - 1L)
        val keepMax = currentChunk + maxCachedChunks - 1L
        val keys = chunks.keys.toList()
        for (idx in keys) {
            if (idx < keepMin || idx > keepMax) {
                chunks.remove(idx)?.cancel()
            }
        }
    }

    private fun fetchChunk(slot: ChunkSlot) {
        val url = resolvedUrl ?: return
        var attempt = 0
        while (attempt < 2 && !slot.cancelled && !closed.get()) {
            attempt++
            try {
                val reqBuilder = Request.Builder().url(url).get()
                activeHeaders.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true)) reqBuilder.header(k, v)
                }
                reqBuilder.header("Range", "bytes=${slot.startOffset}-${slot.endOffset}")
                val call = client.newCall(reqBuilder.build())
                slot.call = call
                call.execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        throw IOException("HTTP ${response.code} for chunk ${slot.index}")
                    }
                    val body = response.body ?: throw IOException("Empty body for chunk ${slot.index}")
                    body.byteStream().use { input ->
                        val tmp = ByteArray(64 * 1024)
                        while (!slot.cancelled && !closed.get()) {
                            val n = input.read(tmp)
                            if (n < 0) break
                            if (n > 0) slot.append(tmp, n)
                        }
                    }
                }
                if (!slot.cancelled && !closed.get()) {
                    slot.markComplete()
                }
                return
            } catch (error: Throwable) {
                if (slot.cancelled || closed.get()) return
                if (attempt >= 2 || slot.bytesAvailable > 0) {
                    slot.markFailed(error)
                    return
                }
            }
        }
    }

    private data class ProbeResult(val finalUrl: String, val totalLength: Long)

    private fun probeRangeSupport(url: String, headers: Map<String, String>): ProbeResult? {
        return runCatching {
            val reqBuilder = Request.Builder().url(url).get()
            headers.forEach { (k, v) ->
                if (!k.equals("Range", ignoreCase = true)) reqBuilder.header(k, v)
            }
            reqBuilder.header("Range", "bytes=0-0")
            client.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code != 206) return@runCatching null
                val contentRange = response.header("Content-Range") ?: return@runCatching null
                val total = parseTotalLength(contentRange) ?: return@runCatching null
                ProbeResult(finalUrl = response.request.url.toString(), totalLength = total)
            }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "ParallelRangeDS"
        private const val MAX_MEMORY_BUDGET_BYTES = 64L * 1024L * 1024L

        internal fun parseTotalLength(contentRange: String): Long? {
            val slash = contentRange.lastIndexOf('/')
            if (slash < 0 || slash == contentRange.lastIndex) return null
            val suffix = contentRange.substring(slash + 1).trim()
            if (suffix == "*") return null
            return suffix.toLongOrNull()?.takeIf { it > 0L }
        }
    }
}
