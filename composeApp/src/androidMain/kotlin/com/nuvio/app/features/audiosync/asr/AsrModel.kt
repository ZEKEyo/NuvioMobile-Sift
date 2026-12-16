package com.nuvio.app.features.audiosync.asr

import android.content.Context
import android.net.ConnectivityManager
import com.nuvio.app.features.audiosync.SpeechModelActions
import com.nuvio.app.features.audiosync.SpeechModelState
import com.nuvio.app.features.audiosync.SubtitleSyncStatus
import com.nuvio.app.features.audiosync.SyncLog
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The English recognition model (about 74 MB), kept in app storage. It is only ever downloaded
 * when the user selects Download in Settings; playback never fetches it.
 * Progress and errors are published to [SubtitleSyncStatus.speechModel].
 *
 * A pre-optimized ORT conversion, which loads faster, comes from Nuvio's mirror at [ORT_DOWNLOAD].
 * When it cannot be fetched, the original ONNX files come from the upstream k2-fsa repository,
 * pinned to a commit. Every file of either format is pinned by size and SHA-256 in
 * [AsrModelFiles], so the host does not have to be trusted.
 */
object AsrModel {
    const val TOKENS = AsrModelFiles.TOKENS
    const val DOWNLOAD_MB = AsrModelFiles.DOWNLOAD_MB

    private const val ONNX_VERSION = AsrModelFiles.ONNX_VERSION
    private const val ORT_VERSION = AsrModelFiles.ORT_VERSION
    private val ORT_DOWNLOAD: String? = AsrModelFiles.ORT_DOWNLOAD
    private const val ONNX_DOWNLOAD = AsrModelFiles.ONNX_DOWNLOAD
    private val ONNX_UPSTREAM_NAMES = AsrModelFiles.ONNX_UPSTREAM_NAMES

    private val downloading = AtomicBoolean(false)

    @Volatile
    private var downloadingTier: String? = null

    @Volatile
    private var appContext: Context? = null

    /** Registers the Settings actions and publishes the current state. Call once at app start. */
    fun initialize(context: Context) {
        appContext = context.applicationContext
        SubtitleSyncStatus.modelActions = object : SpeechModelActions {
            override fun download() = downloadPro()

            override fun delete() {
                val ctx = appContext ?: return
                if (downloading.get()) return
                parakeetDirectory(ctx).deleteRecursively()
                ortDirectory(ctx).deleteRecursively()
                onnxDirectory(ctx).deleteRecursively()
                SharedRecognizer.invalidateIfUnused()
                publish(ctx)
            }

            override fun downloadPro() {
                val ctx = appContext ?: return
                Thread({ downloadParakeet(ctx) }, "NuvioAsrProDownload").apply { isDaemon = true }.start()
            }

            override fun deletePro() {
                val ctx = appContext ?: return
                if (downloading.get()) return
                parakeetDirectory(ctx).deleteRecursively()
                SharedRecognizer.invalidateIfUnused()
                publish(ctx)
            }

            override fun downloadCompact() {
                val ctx = appContext ?: return
                Thread({ download(ctx) }, "NuvioAsrCompactDownload").apply { isDaemon = true }.start()
            }

            override fun deleteCompact() {
                val ctx = appContext ?: return
                if (downloading.get()) return
                ortDirectory(ctx).deleteRecursively()
                onnxDirectory(ctx).deleteRecursively()
                SharedRecognizer.invalidateIfUnused()
                publish(ctx)
            }
        }
        publish(context)
    }

    private fun parakeetDirectory(context: Context): File = File(context.filesDir, "audiosync/asr/${AsrModelFiles.PARAKEET_VERSION}")

    private fun ortDirectory(context: Context): File = File(context.filesDir, "audiosync/asr/$ORT_VERSION")

    private fun onnxDirectory(context: Context): File = File(context.filesDir, "audiosync/asr/$ONNX_VERSION")

    fun isProReady(context: Context): Boolean =
        AsrModelFiles.isComplete(parakeetDirectory(context), AsrModelFiles.parakeet)

    fun isCompactReady(context: Context): Boolean =
        AsrModelFiles.isComplete(ortDirectory(context), AsrModelFiles.optimized) ||
            AsrModelFiles.isComplete(onnxDirectory(context), AsrModelFiles.legacy)

    /** The complete model to load: Parakeet Pro when present, else Compact ORT/ONNX. */
    fun directory(context: Context): File {
        val pro = parakeetDirectory(context)
        if (AsrModelFiles.isComplete(pro, AsrModelFiles.parakeet)) return pro
        val ort = ortDirectory(context)
        if (AsrModelFiles.isComplete(ort, AsrModelFiles.optimized)) return ort
        return onnxDirectory(context).takeIf { AsrModelFiles.isComplete(it, AsrModelFiles.legacy) } ?: ort
    }

    fun isReady(context: Context): Boolean = isProReady(context) || isCompactReady(context)

    fun activeModelLabel(context: Context): String = when {
        isProReady(context) -> "Parakeet Pro (0.6B v2)"
        isCompactReady(context) -> "Zipformer Compact (74 MB)"
        else -> "None"
    }

    /** Returns `(parakeetBytes, compactBytes, totalBytes)` on disk, or zeros if uninitialized. */
    fun diskUsageBytes(context: Context? = appContext): Triple<Long, Long, Long> {
        val ctx = context ?: return Triple(0L, 0L, 0L)
        fun dirBytes(f: File): Long = if (!f.exists()) 0L else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val pro = dirBytes(parakeetDirectory(ctx))
        val compact = dirBytes(ortDirectory(ctx)) + dirBytes(onnxDirectory(ctx))
        return Triple(pro, compact, pro + compact)
    }

    internal fun appContextOrNull(): Context? = appContext

    fun isUnmetered(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return !manager.isActiveNetworkMetered
    }

    private fun publish(context: Context, progress: Float = 0f, error: String? = null) {
        val pro = isProReady(context)
        val compact = isCompactReady(context)
        SubtitleSyncStatus.publishSpeechModel(
            SpeechModelState(
                supported = true,
                sizeMb = if (pro || (!compact && downloadingTier != "compact")) AsrModelFiles.PARAKEET_DOWNLOAD_MB else DOWNLOAD_MB,
                downloaded = pro || compact,
                downloading = downloading.get(),
                progress = progress,
                error = error,
                proDownloaded = pro,
                compactDownloaded = compact,
                proSizeMb = AsrModelFiles.PARAKEET_DOWNLOAD_MB,
                compactSizeMb = DOWNLOAD_MB,
                activeModelName = activeModelLabel(context),
                downloadingTier = downloadingTier,
            ),
        )
    }

    @Synchronized
    fun downloadParakeet(context: Context): Boolean {
        if (isProReady(context)) {
            publish(context)
            return true
        }
        if (!downloading.compareAndSet(false, true)) return false
        downloadingTier = "pro"
        var error: String? = null
        try {
            publish(context)
            val err = downloadAll(context, parakeetDirectory(context), AsrModelFiles.parakeet) {
                AsrModelFiles.PARAKEET_DOWNLOAD + it
            }
            if (err == null) {
                SharedRecognizer.invalidateIfUnused()
                return true
            }
            error = err
            return false
        } finally {
            downloadingTier = null
            downloading.set(false)
            publish(context, error = error)
        }
    }

    /**
     * Downloads missing files. Blocking; call from a background thread. Returns true when the model
     * is ready afterwards.
     */
    @Synchronized
    fun download(context: Context): Boolean {
        if (isReady(context)) {
            publish(context)
            return true
        }
        if (!downloading.compareAndSet(false, true)) return false
        var error: String? = null
        try {
            publish(context)
            val ortHost = ORT_DOWNLOAD
            val ortFailure = if (ortHost != null) {
                downloadAll(context, ortDirectory(context), AsrModelFiles.optimized) { ortHost + it }
                    ?.also { SyncLog.w("optimized speech model unavailable ($it); downloading the upstream ONNX model") }
                    ?: return true
            } else {
                null
            }
            val onnxFailure = downloadAll(context, onnxDirectory(context), AsrModelFiles.legacy) {
                ONNX_DOWNLOAD + ONNX_UPSTREAM_NAMES.getValue(it)
            } ?: return true
            error = listOfNotNull(ortFailure, onnxFailure).joinToString("; ")
            return false
        } finally {
            downloading.set(false)
            publish(context, error = error)
        }
    }

    /** Downloads the missing [assets] into [directory]. Returns null on success, otherwise a short reason. */
    private fun downloadAll(
        context: Context,
        directory: File,
        assets: List<AsrModelFiles.Asset>,
        url: (name: String) -> String,
    ): String? {
        if (!directory.isDirectory && !directory.mkdirs()) return "could not create model directory"
        val totalBytes = assets.sumOf { it.size }
        var doneBytes = 0L
        for (asset in assets) {
            val file = File(directory, asset.name)
            if (!file.isFile || file.length() != asset.size) {
                val onBytes: (Long) -> Unit = { bytes ->
                    publish(context, progress = (doneBytes + bytes).toFloat() / totalBytes)
                }
                fetch(url(asset.name), directory, asset, onBytes)?.let { return it }
            }
            doneBytes += asset.size
        }
        return if (AsrModelFiles.isComplete(directory, assets)) null else "downloaded files are incomplete"
    }

    /** Returns null on success, otherwise a short reason. */
    private fun fetch(url: String, directory: File, asset: AsrModelFiles.Asset, onBytes: (Long) -> Unit): String? {
        var connection: HttpURLConnection? = null
        return try {
            var location = URL(url)
            var redirects = 0
            // HttpURLConnection does not follow cross-host redirects (GitHub release or Hugging Face -> CDN).
            while (true) {
                val current = (location.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                }
                connection = current
                if (current.responseCode !in 300..399) break
                if (++redirects > 5) return "too many redirects"
                val next = current.getHeaderField("Location") ?: return "missing redirect location"
                location = URL(location, next)
                current.disconnect()
            }
            val response = checkNotNull(connection)
            if (response.responseCode != 200) {
                val code = response.responseCode
                SyncLog.w("model download HTTP $code for $url")
                return "HTTP $code"
            }
            // Size and SHA-256 are verified on the .part file before it is moved into place.
            response.inputStream.use { input ->
                AsrModelFiles.saveVerified(input, directory, asset, onBytes)
            }
            null
        } catch (failure: Exception) {
            SyncLog.w("model download failed for $url: ${failure.message}")
            failure.message ?: failure.javaClass.simpleName
        } finally {
            connection?.disconnect()
        }
    }
}
