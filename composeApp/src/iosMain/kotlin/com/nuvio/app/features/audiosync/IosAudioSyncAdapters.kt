package com.nuvio.app.features.audiosync

import com.nuvio.app.features.audiosync.asr.AsrHotwordEncoder
import com.nuvio.app.features.audiosync.asr.AsrTokens
import com.nuvio.app.features.audiosync.asr.SpeechToText
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
internal class IosAudioSyncSpotReader(private val bridge: AudioSyncNativeBridge) : AudioSyncSpotReader {
    override fun isUnmetered(): Boolean = bridge.isNetworkUnmetered()

    override fun read(request: AudioSyncSpotRequest, sink: AudioSyncSpotSink): AudioSyncSpotResult {
        val result = bridge.readSpots(
            url = request.url,
            headers = request.headers,
            spotsMs = request.spotsMs,
            spotMs = request.spotMs,
            targetBytes = request.targetBytes,
            maxBytes = request.maxBytes,
            minSpotMs = request.minSpotMs,
            audioLanguage = request.audioLanguage,
            sink = object : AudioSyncNativePcmSink {
                override fun isCancelled(): Boolean = sink.isCancelled()

                override fun onPcm(samples: NSData, frames: Int, sampleRate: Int, timeUs: Long) {
                    val count = minOf(frames, (samples.length / 4u).toInt())
                    if (count <= 0) return
                    val floats = FloatArray(count)
                    floats.usePinned { pinned ->
                        memcpy(pinned.addressOf(0), samples.bytes, (count * 4).convert())
                    }
                    sink.onPcm(floats, count, sampleRate, timeUs)
                }

                override fun onSpotEnd() {
                    sink.onSpotEnd()
                }
            },
        )
        return AudioSyncSpotResult(result.sampled, result.bytes, result.failure)
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class IosSpeechToText(
    private val native: AudioSyncNativeRecognizer,
    private val hotwordEncoder: AsrHotwordEncoder?,
) : SpeechToText {
    override fun transcribe(samples: FloatArray): List<Pair<Double, String>> =
        transcribe(samples, emptyList())

    override fun transcribe(samples: FloatArray, hotwords: Collection<String>): List<Pair<Double, String>> {
        if (samples.isEmpty()) return emptyList()
        // Normalize quiet anime dialogue (addresses k2-fsa/sherpa-onnx#4024 on Parakeet & boosts Zipformer).
        val normalized = normalizeAsrGain(samples)
        val data = normalized.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = (normalized.size * 4).convert())
        }
        val encodedHotwords = if (hotwords.isNotEmpty() && hotwordEncoder != null) {
            hotwordEncoder.encode(hotwords)
        } else {
            ""
        }
        val transcript = if (encodedHotwords.isNotEmpty()) {
            native.transcribeWithHotwords(data, normalized.size, encodedHotwords)
        } else {
            native.transcribe(data, normalized.size)
        }
        return AsrTokens.merge(transcript.tokens, transcript.timestamps)
    }

    private fun normalizeAsrGain(samples: FloatArray): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = if (s < 0f) -s else s
            if (a > peak) peak = a
        }
        if (peak < 0.012f || peak >= 0.60f) return samples
        val gain = (0.78f / peak).coerceAtMost(12f)
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-0.98f, 0.98f) }
    }
}

internal object IosSharedRecognizer {
    private const val COMPACT_THREADS = 2
    private const val PARAKEET_THREADS = 4
    private const val IDLE_RELEASE_MS = 60_000L

    private val lock = SynchronizedObject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var native: AudioSyncNativeRecognizer? = null
    private var speechToText: SpeechToText? = null
    private var loadedModelType: String? = null
    private var users = 0
    private var releaseJob: Job? = null

    fun invalidate() {
        synchronized(lock) {
            if (users == 0) {
                releaseJob?.cancel()
                releaseJob = null
                native?.close()
                native = null
                speechToText = null
                loadedModelType = null
            }
        }
    }

    fun acquire(bridge: AudioSyncNativeBridge): SpeechToText? {
        synchronized(lock) {
            releaseJob?.cancel()
            releaseJob = null
            val files = IosAsrModel.recognizerFiles() ?: return null
            if (speechToText != null && (loadedModelType == files.modelType || users > 0)) {
                users++
                return speechToText
            }
            if (native != null) {
                native?.close()
                native = null
                speechToText = null
                loadedModelType = null
            }
            val threads = if (files.isParakeet) PARAKEET_THREADS else COMPACT_THREADS
            val created = bridge.createRecognizer(
                encoder = files.encoder,
                decoder = files.decoder,
                joiner = files.joiner,
                tokens = files.tokens,
                threads = threads,
                provider = files.provider,
                modelType = files.modelType,
            ) ?: return null
            native = created
            loadedModelType = files.modelType
            users = 1
            com.nuvio.app.features.sift.SiftDiagnostics.record(
                "ASR",
                "loaded ${IosAsrModel.activeModelLabel()} (type=${files.modelType}, threads=$threads, hotwords=${files.isParakeet})",
            )
            val encoder = if (files.isParakeet) loadHotwordEncoder(files.tokens) else null
            return IosSpeechToText(created, encoder).also { speechToText = it }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun loadHotwordEncoder(tokensPath: String): AsrHotwordEncoder? = runCatching {
        val contents = NSString.stringWithContentsOfFile(tokensPath, NSUTF8StringEncoding, null)
            ?: return null
        AsrHotwordEncoder.fromTokensText(contents)
    }.getOrNull()

    fun release() {
        synchronized(lock) {
            if (users == 0) return
            users--
            if (users > 0) return
            releaseJob = scope.launch {
                delay(IDLE_RELEASE_MS)
                synchronized(lock) {
                    if (users == 0) {
                        native?.close()
                        native = null
                        speechToText = null
                    }
                }
            }
        }
    }
}

internal class IosAudioSyncRecognizers(private val bridge: AudioSyncNativeBridge) : AudioSyncRecognizers {
    override fun isModelReady(): Boolean = IosAsrModel.isReady()

    override fun acquire(): SpeechToText? = IosSharedRecognizer.acquire(bridge)

    override fun release() {
        IosSharedRecognizer.release()
    }
}
