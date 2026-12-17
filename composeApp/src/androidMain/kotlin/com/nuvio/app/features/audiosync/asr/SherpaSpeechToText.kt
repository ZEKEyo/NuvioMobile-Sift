package com.nuvio.app.features.audiosync.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/**
 * English speech recognition with sherpa-onnx (Apache-2.0) and an int8 Zipformer transducer
 * trained on GigaSpeech (podcasts and YouTube, close to film dialogue). Runs fully on-device.
 */
class SherpaSpeechToText(
    modelDir: File,
    threads: Int,
    /** Trades some speed for a smaller footprint (see [AsrModelFiles.provider]). */
    lowMemory: Boolean = false,
) : SpeechToText, AutoCloseable {
    val modelFormat = AsrModelFiles.format(modelDir)
    val isParakeetModel = AsrModelFiles.isParakeet(modelDir)
    private val parakeetHotwordEncoder: AsrHotwordEncoder? = if (isParakeetModel) {
        runCatching { AsrHotwordEncoder.fromTokensText(File(modelDir, AsrModel.TOKENS).readText()) }.getOrNull()
    } else {
        null
    }
    private val recognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(modelDir, "encoder.int8.${modelFormat.extension}").absolutePath,
                    decoder = File(modelDir, "decoder.int8.${modelFormat.extension}").absolutePath,
                    joiner = File(modelDir, "joiner.int8.${modelFormat.extension}").absolutePath,
                ),
                tokens = File(modelDir, AsrModel.TOKENS).absolutePath,
                numThreads = if (isParakeetModel && !lowMemory) maxOf(threads, 4) else threads,
                modelType = if (isParakeetModel) AsrModelFiles.PARAKEET_MODEL_TYPE else AsrModelFiles.ZIPFORMER_MODEL_TYPE,
                provider = AsrModelFiles.provider(modelDir, modelFormat, lowMemory),
            ),
            decodingMethod = if (isParakeetModel) "modified_beam_search" else "greedy_search",
            maxActivePaths = 4,
            hotwordsScore = AsrHotwordEncoder.PARAKEET_HOTWORDS_SCORE,
        ),
    )

    override fun transcribe(samples: FloatArray): List<Pair<Double, String>> =
        transcribe(samples, emptyList())

    override fun transcribe(samples: FloatArray, hotwords: Collection<String>): List<Pair<Double, String>> {
        val encoded = if (isParakeetModel && hotwords.isNotEmpty() && parakeetHotwordEncoder != null) {
            parakeetHotwordEncoder.encode(hotwords)
        } else {
            ""
        }
        val stream = if (encoded.isNotEmpty()) {
            runCatching { recognizer.createStream(encoded) }.getOrElse { recognizer.createStream() }
        } else {
            recognizer.createStream()
        }
        try {
            val normalized = normalizeGain(samples)
            stream.acceptWaveform(normalized, SAMPLE_RATE)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            return mergeTokens(result.tokens, result.timestamps)
        } finally {
            stream.release()
        }
    }

    private fun normalizeGain(samples: FloatArray): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = if (s < 0f) -s else s
            if (a > peak) peak = a
        }
        if (peak < 0.012f || peak >= 0.60f) return samples
        val gain = (0.78f / peak).coerceAtMost(12f)
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-0.98f, 0.98f) }
    }

    override fun close() = recognizer.release()

    companion object {
        private const val SAMPLE_RATE = 16_000

        /** BPE pieces starting with "▁" (or a space) begin a new word. */
        fun mergeTokens(tokens: Array<String>, timestamps: FloatArray): List<Pair<Double, String>> =
            AsrTokens.merge(tokens.asList(), timestamps.map { it.toDouble() })
    }
}
