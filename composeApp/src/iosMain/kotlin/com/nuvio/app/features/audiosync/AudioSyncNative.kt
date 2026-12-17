package com.nuvio.app.features.audiosync

import kotlin.concurrent.Volatile
import platform.Foundation.NSData

interface AudioSyncNativePcmSink {
    fun isCancelled(): Boolean

    fun onPcm(samples: NSData, frames: Int, sampleRate: Int, timeUs: Long)

    fun onSpotEnd()
}

class AudioSyncNativeSpotResult(val sampled: Int, val bytes: Long, val failure: String?)

class AudioSyncNativeTranscript(val tokens: List<String>, val timestamps: List<Double>)

class AudioSyncNativeVisualDetection(val startMs: Long, val endMs: Long, val confidence: Float)

interface AudioSyncNativeRecognizer {
    fun transcribe(samples: NSData, frames: Int): AudioSyncNativeTranscript

    fun transcribeWithHotwords(samples: NSData, frames: Int, hotwords: String): AudioSyncNativeTranscript

    fun close()
}

interface AudioSyncNativeDownloadProgress {
    fun onBytes(written: Long)
}

interface AudioSyncNativeBridge {
    fun isNetworkUnmetered(): Boolean

    fun readSpots(
        url: String,
        headers: Map<String, String>,
        spotsMs: List<Long>,
        spotMs: Long,
        targetBytes: Long,
        maxBytes: Long,
        minSpotMs: Long,
        audioLanguage: String?,
        sink: AudioSyncNativePcmSink,
    ): AudioSyncNativeSpotResult

    fun createRecognizer(
        encoder: String,
        decoder: String,
        joiner: String,
        tokens: String,
        threads: Int,
        provider: String,
        modelType: String,
    ): AudioSyncNativeRecognizer?

    fun downloadFile(
        url: String,
        destinationPath: String,
        expectedSize: Long,
        sha256: String,
        progress: AudioSyncNativeDownloadProgress,
    ): String?

    fun aiProofreaderStatus(): String

    fun proofreadDubtitle(instructions: String, prompt: String): String?

    fun scanVisualSceneAhead(
        url: String,
        headers: Map<String, String>,
        startMs: Long,
        endMs: Long,
    ): AudioSyncNativeVisualDetection?

    fun grabSeekThumbnail(
        url: String,
        headers: Map<String, String>,
        positionMs: Long,
    ): NSData?
}

object AudioSyncNativeRegistry {
    @Volatile
    internal var bridge: AudioSyncNativeBridge? = null
        private set

    fun register(bridge: AudioSyncNativeBridge) {
        this.bridge = bridge
    }

    /** Called by Swift's FFmpeg spot reader when an embedded MKV/MP4 text subtitle packet is read. */
    fun recordEmbeddedSubtitleCue(
        url: String,
        subtitleId: Int,
        language: String?,
        title: String?,
        startUs: Long,
        endUs: Long,
        text: String,
    ) {
        com.nuvio.app.features.sift.dubtitle.EmbeddedMkvSubtitleStore.recordCue(
            sourceUrl = url,
            subtitleId = subtitleId,
            language = language,
            title = title,
            startUs = startUs,
            endUs = endUs,
            text = text,
        )
    }
}
