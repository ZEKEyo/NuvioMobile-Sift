package com.nuvio.app.features.audiosync

import com.nuvio.app.features.audiosync.asr.AsrModelFiles
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile

internal object IosAsrModel {
    class RecognizerFiles(
        val encoder: String,
        val decoder: String,
        val joiner: String,
        val tokens: String,
        val provider: String,
        val modelType: String,
        val isParakeet: Boolean,
    )

    private val downloading = atomic(false)
    @Volatile
    private var downloadingTier: String? = null

    @OptIn(ExperimentalForeignApi::class)
    fun initialize() {
        SubtitleSyncStatus.modelActions = object : SpeechModelActions {
            // Default download on iPhone is Parakeet Pro (single unified model — no 74 MB model needed).
            override fun download() = downloadPro()

            override fun delete() {
                if (downloading.value) return
                deletePro()
                deleteCompact()
            }

            override fun downloadPro() {
                startAudioSyncThread("NuvioAsrProDownload") { downloadParakeetModel() }
            }

            override fun deletePro() {
                if (downloading.value) return
                val fileManager = NSFileManager.defaultManager
                parakeetDirectory()?.let { fileManager.removeItemAtPath(it, null) }
                IosSharedRecognizer.invalidate()
                publish()
            }

            override fun downloadCompact() {
                startAudioSyncThread("NuvioAsrCompactDownload") { downloadCompactModel() }
            }

            override fun deleteCompact() {
                if (downloading.value) return
                val fileManager = NSFileManager.defaultManager
                ortDirectory()?.let { fileManager.removeItemAtPath(it, null) }
                onnxDirectory()?.let { fileManager.removeItemAtPath(it, null) }
                IosSharedRecognizer.invalidate()
                publish()
            }
        }
        publish()
    }

    fun isProReady(): Boolean =
        parakeetDirectory()?.let { isComplete(it, AsrModelFiles.parakeet) } == true

    fun isCompactReady(): Boolean =
        ortDirectory()?.let { isComplete(it, AsrModelFiles.optimized) } == true ||
            onnxDirectory()?.let { isComplete(it, AsrModelFiles.legacy) } == true

    fun isReady(): Boolean = isProReady() || isCompactReady()

    fun activeModelLabel(): String = when {
        isProReady() -> "Parakeet Pro (0.6B v2)"
        isCompactReady() -> "Zipformer Compact (74 MB)"
        else -> "None"
    }

    /** Bytes used on disk by Parakeet Pro, Compact Zipformer, and total ASR directory. */
    fun diskUsageBytes(): Triple<Long, Long, Long> {
        val pro = parakeetDirectory()?.let(::directorySizeBytes) ?: 0L
        val compact = (ortDirectory()?.let(::directorySizeBytes) ?: 0L) +
            (onnxDirectory()?.let(::directorySizeBytes) ?: 0L)
        return Triple(pro, compact, pro + compact)
    }

    fun recognizerFiles(): RecognizerFiles? {
        // Always prefer Parakeet TDT 0.6B v2 when installed (single unified model for everything).
        parakeetDirectory()?.takeIf { isComplete(it, AsrModelFiles.parakeet) }?.let { dir ->
            return RecognizerFiles(
                encoder = "$dir/encoder.int8.onnx",
                decoder = "$dir/decoder.int8.onnx",
                joiner = "$dir/joiner.int8.onnx",
                tokens = "$dir/${AsrModelFiles.TOKENS}",
                provider = provider(dir, AsrModelFiles.Format.ONNX),
                modelType = AsrModelFiles.PARAKEET_MODEL_TYPE,
                isParakeet = true,
            )
        }
        val (directory, format) = readyCompactDirectory() ?: return null
        return RecognizerFiles(
            encoder = "$directory/encoder.int8.${format.extension}",
            decoder = "$directory/decoder.int8.${format.extension}",
            joiner = "$directory/joiner.int8.${format.extension}",
            tokens = "$directory/${AsrModelFiles.TOKENS}",
            provider = provider(directory, format),
            modelType = AsrModelFiles.ZIPFORMER_MODEL_TYPE,
            isParakeet = false,
        )
    }

    private fun baseDirectory(): String? {
        val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String ?: return null
        return "$support/audiosync/asr"
    }

    private fun parakeetDirectory(): String? = baseDirectory()?.let { "$it/${AsrModelFiles.PARAKEET_VERSION}" }

    private fun ortDirectory(): String? = baseDirectory()?.let { "$it/${AsrModelFiles.ORT_VERSION}" }

    private fun onnxDirectory(): String? = baseDirectory()?.let { "$it/${AsrModelFiles.ONNX_VERSION}" }

    private fun readyCompactDirectory(): Pair<String, AsrModelFiles.Format>? {
        ortDirectory()?.takeIf { isComplete(it, AsrModelFiles.optimized) }?.let { return it to AsrModelFiles.Format.ORT }
        onnxDirectory()?.takeIf { isComplete(it, AsrModelFiles.legacy) }?.let { return it to AsrModelFiles.Format.ONNX }
        return null
    }

    private fun isComplete(directory: String, assets: List<AsrModelFiles.Asset>): Boolean =
        assets.all { asset -> fileSize("$directory/${asset.name}") == asset.size }

    @OptIn(ExperimentalForeignApi::class)
    private fun fileSize(path: String): Long? {
        val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return null
        return (attributes[NSFileSize] as? NSNumber)?.longLongValue
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun directorySizeBytes(directory: String): Long {
        val fm = NSFileManager.defaultManager
        val items = fm.subpathsAtPath(directory) ?: return 0L
        var sum = 0L
        for (item in items) {
            val rel = item as? String ?: continue
            sum += fileSize("$directory/$rel") ?: 0L
        }
        return sum
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    private fun provider(directory: String, format: AsrModelFiles.Format): String {
        val settings = AsrModelFiles.providerSettings(format, lowMemory = false)
        if (settings.isEmpty()) return "cpu"
        val path = "$directory/cpu.conf"
        val text = settings.joinToString(separator = "\n", postfix = "\n")
        val current = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
        if (current != text) NSString.create(string = text).writeToFile(path, true, NSUTF8StringEncoding, null)
        return "cpu:$path"
    }

    private fun publish(progress: Float = 0f, error: String? = null) {
        val pro = isProReady()
        val compact = isCompactReady()
        SubtitleSyncStatus.publishSpeechModel(
            SpeechModelState(
                supported = AudioSyncNativeRegistry.bridge != null,
                sizeMb = if (pro || (!compact && downloadingTier != "compact")) AsrModelFiles.PARAKEET_DOWNLOAD_MB else AsrModelFiles.DOWNLOAD_MB,
                downloaded = pro || compact,
                downloading = downloading.value,
                progress = progress,
                error = error,
                proDownloaded = pro,
                compactDownloaded = compact,
                proSizeMb = AsrModelFiles.PARAKEET_DOWNLOAD_MB,
                compactSizeMb = AsrModelFiles.DOWNLOAD_MB,
                activeModelName = activeModelLabel(),
                downloadingTier = downloadingTier,
            ),
        )
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun downloadParakeetModel() {
        if (isProReady()) {
            publish()
            return
        }
        val bridge = AudioSyncNativeRegistry.bridge ?: return publish(error = "unsupported")
        if (!downloading.compareAndSet(expect = false, update = true)) return
        downloadingTier = "pro"
        var error: String? = null
        try {
            publish()
            val directory = parakeetDirectory() ?: return
            error = downloadAll(bridge, directory, AsrModelFiles.parakeet) { AsrModelFiles.PARAKEET_DOWNLOAD + it }
            if (error == null) {
                // Parakeet replaces the old 74 MB Compact model — switch immediately so playback uses Pro.
                IosSharedRecognizer.invalidate()
            }
        } finally {
            downloadingTier = null
            downloading.value = false
            publish(error = error)
        }
    }

    private fun downloadCompactModel() {
        if (isCompactReady()) {
            publish()
            return
        }
        val bridge = AudioSyncNativeRegistry.bridge ?: return publish(error = "unsupported")
        if (!downloading.compareAndSet(expect = false, update = true)) return
        downloadingTier = "compact"
        var error: String? = null
        try {
            publish()
            val ortHost = AsrModelFiles.ORT_DOWNLOAD
            val ortFailure = if (ortHost != null) {
                val directory = ortDirectory() ?: return
                downloadAll(bridge, directory, AsrModelFiles.optimized) { ortHost + it } ?: return
            } else {
                null
            }
            val directory = onnxDirectory() ?: return
            error = downloadAll(bridge, directory, AsrModelFiles.legacy) {
                AsrModelFiles.ONNX_DOWNLOAD + AsrModelFiles.ONNX_UPSTREAM_NAMES.getValue(it)
            }?.let { onnxFailure -> ortFailure?.let { "$it; $onnxFailure" } ?: onnxFailure }
            if (error == null) {
                IosSharedRecognizer.invalidate()
            }
        } finally {
            downloadingTier = null
            downloading.value = false
            publish(error = error)
        }
    }

    private fun downloadAll(
        bridge: AudioSyncNativeBridge,
        directory: String,
        assets: List<AsrModelFiles.Asset>,
        url: (String) -> String,
    ): String? {
        val total = assets.sumOf { it.size }.coerceAtLeast(1L)
        var done = 0L
        for (asset in assets) {
            val path = "$directory/${asset.name}"
            if (fileSize(path) == asset.size) {
                done += asset.size
                continue
            }
            val base = done
            val failure = bridge.downloadFile(
                url = url(asset.name),
                destinationPath = path,
                expectedSize = asset.size,
                sha256 = asset.sha256,
                progress = object : AudioSyncNativeDownloadProgress {
                    override fun onBytes(written: Long) {
                        publish(progress = ((base + written).toFloat() / total).coerceIn(0f, 1f))
                    }
                },
            )
            if (failure != null) return failure
            done += asset.size
        }
        return null
    }
}
