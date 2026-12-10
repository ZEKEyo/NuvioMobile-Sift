package com.nuvio.app.features.sift

import com.nuvio.app.features.audiosync.AudioSyncRecognizers
import com.nuvio.app.features.audiosync.AudioSyncSpotReader
import com.nuvio.app.features.audiosync.AudioSyncSpotRequest
import com.nuvio.app.features.audiosync.AudioSyncSpotSink
import com.nuvio.app.features.audiosync.SileroVad
import com.nuvio.app.features.audiosync.SileroVadBundle
import com.nuvio.app.features.audiosync.SpeechAnalyzer
import com.nuvio.app.features.audiosync.SpeechTimeline
import com.nuvio.app.features.audiosync.asr.SpeechSegmenter
import com.nuvio.app.features.audiosync.asr.SpeechToText
import com.nuvio.app.features.audiosync.startAudioSyncThread
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.min
import kotlinx.atomicfu.atomic

/**
 * Listens ahead of playback on a background thread using Nuvio's spot audio decoder, Silero VAD,
 * and shared on-device sherpa-onnx speech recogniser. Feeds heard words and speech bursts into
 * [SiftEngine] (for word-exact swear muting) and optionally to [onHeardWords] (for dubtitles).
 *
 * - Guided mode (addon subtitles loaded, listen-all off, dubtitle hunt inactive): only reads
 *   coalesced short audio windows around upcoming flagged swear cues.
 * - Continuous mode (listen-all on, built-in/no subtitles, or dubtitle hunt active): reads
 *   rolling 25 s windows staying 18-40 s ahead of the playhead.
 */
internal class SiftAudioListener(
    private val engine: SiftEngine,
    private val reader: AudioSyncSpotReader,
    private val recognizers: AudioSyncRecognizers,
    private val sourceUrl: String,
    private val sourceHeaders: Map<String, String>,
    private val selectedAudioLanguage: () -> String?,
    private val isPlaying: () -> Boolean,
    private val wantsDubtitleAudio: () -> Boolean = { false },
    private val onHeardWords: (List<HeardWord>) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    @Volatile
    var playheadUs: Long = 0L

    @Volatile
    var coveredUntilUs: Long = -1L
        private set

    private val started = atomic(false)
    private val released = atomic(false)
    private val seekGeneration = atomic(0)

    fun start() {
        if (!started.compareAndSet(expect = false, update = true)) return
        startAudioSyncThread("NuvioSiftListener") { runLoop() }
    }

    fun onSeek(positionUs: Long) {
        playheadUs = positionUs
        coveredUntilUs = -1L
        seekGeneration.incrementAndGet()
    }

    fun release() {
        released.value = true
    }

    /** True once the listener has decoded past [targetUs] (used by Head Start). */
    fun hasCovered(targetUs: Long): Boolean = coveredUntilUs >= targetUs

    private fun runLoop() {
        var recognizer: SpeechToText? = null
        var analyzer: SpeechAnalyzer? = null
        var segmenter: SpeechSegmenter? = null
        var vadUnavailable = false
        var lastGen = seekGeneration.value
        var consecutiveFailures = 0

        try {
            while (!released.value) {
                val gen = seekGeneration.value
                if (gen != lastGen) {
                    lastGen = gen
                    coveredUntilUs = -1L
                    consecutiveFailures = 0
                    analyzer?.reset()
                }

                val needSift = engine.isListening()
                val needDubtitle = wantsDubtitleAudio()
                if (!needSift && !needDubtitle) {
                    siftSleepMs(250L)
                    continue
                }

                if (!recognizers.isModelReady()) {
                    siftSleepMs(1_000L)
                    continue
                }

                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    siftSleepMs(1_500L)
                    continue
                }

                if (recognizer == null) {
                    recognizer = runCatching { recognizers.acquire() }.getOrNull()
                    if (recognizer == null) {
                        siftSleepMs(1_000L)
                        continue
                    }
                    log("Sift speech recogniser acquired")
                }

                if (analyzer == null && !vadUnavailable) {
                    val weights = runCatching { SileroVadBundle.load() }.getOrNull()
                    if (weights == null) {
                        vadUnavailable = true
                        log("Silero VAD weights unavailable")
                        return
                    }
                    val activeRecognizer = recognizer
                    val seg = SpeechSegmenter { startFrame, samples ->
                        processSegment(startFrame, samples, activeRecognizer)
                    }
                    val an = SpeechAnalyzer(SileroVad(weights), SpeechTimeline()).apply {
                        chunkListener = seg
                    }
                    segmenter = seg
                    analyzer = an
                }

                val an = analyzer ?: return
                val seg = segmenter ?: return

                val nowUs = playheadUs
                val guided = engine.cuesKnown() && !engine.isListenAll() && !needDubtitle
                if (guided) {
                    val scanFrom = max(max(0L, nowUs - 1_000_000L), coveredUntilUs)
                    val scanTo = nowUs + GUIDED_LOOKAHEAD_US
                    val cues = engine.upcomingFlaggedCues(scanFrom, scanTo)
                    if (cues.isEmpty()) {
                        coveredUntilUs = max(coveredUntilUs, scanTo - 3_000_000L)
                        siftSleepMs(250L)
                        continue
                    }
                    val windows = coalesceCueWindows(cues, minStartUs = max(0L, nowUs - 1_500_000L))
                    if (windows.isEmpty()) {
                        siftSleepMs(250L)
                        continue
                    }
                    var anyFailed = false
                    for ((winStartUs, winEndUs) in windows) {
                        if (released.value || seekGeneration.value != gen) break
                        val spotMs = ((winEndUs - winStartUs) / 1_000L).coerceIn(3_000L, MAX_GUIDED_SPOT_MS)
                        val ok = readWindow(
                            startMs = winStartUs / 1_000L,
                            spotMs = spotMs,
                            gen = gen,
                            analyzer = an,
                            segmenter = seg,
                        )
                        if (!ok) {
                            anyFailed = true
                            break
                        }
                        if (seekGeneration.value == gen) {
                            coveredUntilUs = max(coveredUntilUs, winStartUs + spotMs * 1_000L)
                        }
                    }
                    if (anyFailed && !released.value && seekGeneration.value == gen) {
                        consecutiveFailures++
                        siftSleepMs(1_500L)
                    } else if (seekGeneration.value == gen) {
                        consecutiveFailures = 0
                    }
                } else {
                    val aheadLimit = if (isPlaying()) CONTINUOUS_AHEAD_US else PAUSED_AHEAD_US
                    if (coveredUntilUs >= nowUs + aheadLimit) {
                        siftSleepMs(250L)
                        continue
                    }
                    val startUs = max(0L, max(nowUs - 1_000_000L, coveredUntilUs - 500_000L))
                    val ok = readWindow(
                        startMs = startUs / 1_000L,
                        spotMs = CONTINUOUS_SPOT_MS,
                        gen = gen,
                        analyzer = an,
                        segmenter = seg,
                    )
                    if (released.value || seekGeneration.value != gen) continue
                    if (ok) {
                        consecutiveFailures = 0
                        coveredUntilUs = max(coveredUntilUs, startUs + CONTINUOUS_SPOT_MS * 1_000L)
                    } else {
                        consecutiveFailures++
                        siftSleepMs(1_500L)
                    }
                }
            }
        } finally {
            if (recognizer != null) {
                runCatching { recognizers.release() }
            }
        }
    }

    private fun readWindow(
        startMs: Long,
        spotMs: Long,
        gen: Int,
        analyzer: SpeechAnalyzer,
        segmenter: SpeechSegmenter,
    ): Boolean {
        analyzer.reset()
        val request = AudioSyncSpotRequest(
            url = sourceUrl,
            headers = sourceHeaders,
            spotsMs = listOf(startMs),
            spotMs = spotMs,
            targetBytes = MAX_WINDOW_BYTES,
            maxBytes = MAX_WINDOW_BYTES,
            minSpotMs = spotMs,
            audioLanguage = selectedAudioLanguage(),
        )
        val result = runCatching {
            reader.read(
                request,
                object : AudioSyncSpotSink {
                    override fun isCancelled(): Boolean =
                        released.value || seekGeneration.value != gen

                    override fun onPcm(samples: FloatArray, count: Int, sampleRate: Int, timeUs: Long) {
                        if (released.value || seekGeneration.value != gen) return
                        analyzer.accept(samples, count, sampleRate, timeUs)
                    }

                    override fun onSpotEnd() {
                        segmenter.flush()
                    }
                },
            )
        }.getOrElse { error ->
            log("Sift audio spot read failed: ${error.message}")
            return false
        }
        segmenter.flush()
        if (result.failure != null && result.sampled == 0) {
            log("Sift audio spot read failed: ${result.failure}")
            return false
        }
        return true
    }

    private fun processSegment(startFrame: Int, samples: FloatArray, recognizer: SpeechToText) {
        if (released.value || samples.isEmpty()) return
        val startUs = startFrame.toLong() * SpeechTimeline.FRAME_DURATION_US
        val endUs = startUs + samples.size.toLong() * 1_000_000L / SileroVad.SAMPLE_RATE
        if (endUs < playheadUs - 2_000_000L) return
        val wantsForSift = engine.wantsSpeech(startUs, endUs)
        val wantsForDubtitle = wantsDubtitleAudio()
        if (!wantsForSift && !wantsForDubtitle) return

        val words = runCatching { recognizer.transcribe(samples) }.getOrElse { error ->
            log("Sift transcribe failed: ${error.message}")
            return
        }
        if (released.value) return
        val bursts = SpeechBursts.find(samples, SileroVad.SAMPLE_RATE, startUs)
        engine.onBursts(bursts)
        val heardWords = SiftWordTiming.toHeardWords(startUs, samples, words, engine.matcher())
        engine.onHeard(heardWords)
        if (heardWords.isNotEmpty()) {
            onHeardWords(heardWords)
        }
    }

    companion object {
        private const val GUIDED_LOOKAHEAD_US = 90_000_000L
        private const val CUE_MARGIN_US = 1_800_000L
        private const val MERGE_GAP_US = 8_000_000L
        private const val MAX_GUIDED_SPOT_MS = 35_000L
        private const val CONTINUOUS_SPOT_MS = 25_000L
        private const val CONTINUOUS_AHEAD_US = 20_000_000L
        private const val PAUSED_AHEAD_US = 10_000_000L
        private const val MAX_WINDOW_BYTES = 10_000_000_000L
        private const val MAX_CONSECUTIVE_FAILURES = 4

        internal fun coalesceCueWindows(
            cues: List<CleanCue>,
            minStartUs: Long,
        ): List<Pair<Long, Long>> {
            if (cues.isEmpty()) return emptyList()
            val out = ArrayList<Pair<Long, Long>>()
            var curStart = max(minStartUs, cues[0].startUs - CUE_MARGIN_US)
            var curEnd = max(curStart + 3_000_000L, cues[0].endUs + CUE_MARGIN_US)
            for (i in 1 until cues.size) {
                val nextStart = max(minStartUs, cues[i].startUs - CUE_MARGIN_US)
                val nextEnd = max(nextStart + 3_000_000L, cues[i].endUs + CUE_MARGIN_US)
                val mergedLenMs = (max(curEnd, nextEnd) - curStart) / 1_000L
                if (nextStart <= curEnd + MERGE_GAP_US && mergedLenMs <= MAX_GUIDED_SPOT_MS) {
                    curEnd = max(curEnd, nextEnd)
                } else {
                    out.add(curStart to min(curEnd, curStart + MAX_GUIDED_SPOT_MS * 1_000L))
                    curStart = nextStart
                    curEnd = nextEnd
                }
            }
            out.add(curStart to min(curEnd, curStart + MAX_GUIDED_SPOT_MS * 1_000L))
            return out
        }
    }
}
