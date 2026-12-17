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
 * and shared on-device sherpa-onnx speech recogniser.
 *
 * - **Fast dubtitle spot pass:** When dubtitle matching wants audio, samples 4 short dialogue
 *   spots scattered across the episode (15%, 35%, 55%, 75%) in one FFmpeg session, skipping
 *   opening theme songs and credits so `%` matches appear in seconds without skewing Sift's
 *   playhead look-ahead state.
 * - **Guided mode:** When addon subtitles are loaded and Listen to everything is off, reads only
 *   coalesced short audio windows around upcoming flagged swear cues.
 * - **Continuous mode:** When Listen to everything is on (or built-in/no subtitles), reads
 *   overlapping 25 s rolling windows advancing only to the actual decoded PCM timestamp so early
 *   EOF or seek misses never leave unmonitored gaps.
 */
internal class SiftAudioListener(
    private val engine: SiftEngine,
    private val reader: AudioSyncSpotReader,
    private val recognizers: AudioSyncRecognizers,
    private val sourceUrl: String,
    private val sourceHeaders: Map<String, String>,
    private val selectedAudioLanguage: () -> String?,
    private val isPlaying: () -> Boolean,
    private val isOpening: () -> Boolean = { false },
    private val durationMs: () -> Long = { 0L },
    private val wantsDubtitleAudio: () -> Boolean = { false },
    private val isAutoDubtitleActive: () -> Boolean = { false },
    private val onHeardWords: (List<HeardWord>) -> Unit = {},
    private val onAudioUnavailable: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    @Volatile
    var playheadUs: Long = 0L

    @Volatile
    var coveredUntilUs: Long = -1L
        private set

    @Volatile
    private var coveredFromUs: Long = Long.MAX_VALUE

    private val started = atomic(false)
    private val released = atomic(false)
    private val seekGeneration = atomic(0)
    private val dubtitleSpotsSampled = atomic(false)
    private var totalWordsHeard = 0
    private var droppedHallucinations = 0
    private var speakerBreaksDetected = 0
    private var totalAsrMs = 0L
    private var totalAudioMs = 0L
    private var lastVoiceProfile: SiftVoiceProfile.Fingerprint? = null
    private var lastVoiceEndUs: Long = Long.MIN_VALUE
    private var lastReadFailure: String? = null
    private var unavailableNotified = false
    private var firstContinuousRead = true
    private var lastEmittedContinuousEndUs: Long = Long.MIN_VALUE
    private var pendingDeferredStartUs: Long = Long.MIN_VALUE

    fun start() {
        if (!started.compareAndSet(expect = false, update = true)) return
        startAudioSyncThread("NuvioSiftListener") { runLoop() }
    }

    fun onSeek(positionUs: Long) {
        val prevCoveredFrom = coveredFromUs
        val prevCoveredUntil = coveredUntilUs
        playheadUs = positionUs
        // For short skips (e.g. ±10 s) that land inside the already-transcribed window, keep
        // our decoded coverage intact so we don't needlessly restart FFmpeg or pause playback.
        if (
            prevCoveredFrom != Long.MAX_VALUE &&
            positionUs >= prevCoveredFrom &&
            positionUs + 3_000_000L <= prevCoveredUntil
        ) {
            return
        }
        coveredFromUs = Long.MAX_VALUE
        coveredUntilUs = -1L
        firstContinuousRead = true
        lastEmittedContinuousEndUs = Long.MIN_VALUE
        pendingDeferredStartUs = Long.MIN_VALUE
        seekGeneration.incrementAndGet()
    }

    /** Called when Auto-generated dubtitle (AI) is turned on mid-playback so look-ahead starts right away. */
    fun onAutoDubtitleActivated(positionUs: Long) {
        playheadUs = positionUs
        if (coveredFromUs == Long.MAX_VALUE || positionUs < coveredFromUs || positionUs > coveredUntilUs) {
            coveredFromUs = Long.MAX_VALUE
            coveredUntilUs = -1L
            firstContinuousRead = true
            lastEmittedContinuousEndUs = Long.MIN_VALUE
            pendingDeferredStartUs = Long.MIN_VALUE
            seekGeneration.incrementAndGet()
        }
    }

    /** Called when mpv selects or changes the active audio track (e.g. Japanese -> English on Dual Audio). */
    fun onAudioTrackChanged(positionUs: Long) {
        playheadUs = positionUs
        coveredFromUs = Long.MAX_VALUE
        coveredUntilUs = -1L
        firstContinuousRead = true
        lastEmittedContinuousEndUs = Long.MIN_VALUE
        pendingDeferredStartUs = Long.MIN_VALUE
        dubtitleSpotsSampled.value = false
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
        var feedToSiftEngine = true
        var lastGen = seekGeneration.value
        var consecutiveFailures = 0

        try {
            // Let mpv finish opening the file & applying preferred audio language first so we open
            // the right audio track on Dual Audio streams.
            var openWaitMs = 0L
            while (!released.value && isOpening() && openWaitMs < 4_000L) {
                siftSleepMs(150L)
                openWaitMs += 150L
            }

            while (!released.value) {
                val gen = seekGeneration.value
                if (gen != lastGen) {
                    lastGen = gen
                    coveredUntilUs = -1L
                    lastEmittedContinuousEndUs = Long.MIN_VALUE
                    pendingDeferredStartUs = Long.MIN_VALUE
                    consecutiveFailures = 0
                    analyzer?.reset()
                }

                val needSift = engine.isListening()
                val needDubtitle = wantsDubtitleAudio()
                val needAutoDub = isAutoDubtitleActive()
                if (!needSift && !needDubtitle && !needAutoDub) {
                    siftSleepMs(250L)
                    continue
                }

                if (!recognizers.isModelReady()) {
                    siftSleepMs(1_000L)
                    continue
                }

                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    if (!unavailableNotified) {
                        unavailableNotified = true
                        onAudioUnavailable(lastReadFailure ?: "audio stream unreadable")
                    }
                    siftSleepMs(1_500L)
                    continue
                }

                if (recognizer == null) {
                    recognizer = runCatching { recognizers.acquire() }.getOrNull()
                    if (recognizer == null) {
                        siftSleepMs(1_000L)
                        continue
                    }
                    SiftDiagnostics.record("Listener", "speech recogniser acquired (lang=${selectedAudioLanguage() ?: "auto"})")
                    log("Sift speech recogniser acquired")
                }

                if (analyzer == null && !vadUnavailable) {
                    val weights = runCatching { SileroVadBundle.load() }.getOrNull()
                    if (weights == null) {
                        vadUnavailable = true
                        SiftDiagnostics.record("Listener", "Silero VAD weights unavailable")
                        log("Silero VAD weights unavailable")
                        return
                    }
                    val activeRecognizer = recognizer
                    // Hysteresis VAD: higher onset (0.55) rejects brief fight grunts & breaths,
                    // while lower keep-alive (0.36) preserves soft sentence endings without clipping.
                    val seg = SpeechSegmenter(
                        speechThreshold = 0.36f,
                        onsetThreshold = 0.55f,
                        prerollFrames = 6,
                        tailFrames = 6,
                        hangoverFrames = 14,
                        minSpeechFrames = 4,
                    ) { startFrame, samples ->
                        processSegment(
                            startFrame = startFrame,
                            samples = samples,
                            recognizer = activeRecognizer,
                            forSiftEngine = feedToSiftEngine,
                        )
                    }
                    val an = SpeechAnalyzer(SileroVad(weights), SpeechTimeline()).apply {
                        chunkListener = seg
                    }
                    segmenter = seg
                    analyzer = an
                }

                val an = analyzer ?: return
                val seg = segmenter ?: return

                // Priority 1: Fast scattered dubtitle spot sampling once per audio track so anime
                // opening songs never stall dubtitle matching for 90+ seconds.
                // Skip blocking on scattered spots if the user already turned on AI Auto-Dubtitle
                // and needs immediate look-ahead around the playhead.
                if (
                    needDubtitle &&
                    !needAutoDub &&
                    dubtitleSpotsSampled.compareAndSet(expect = false, update = true)
                ) {
                    val spots = planDubtitleSpots(durationMs())
                    SiftDiagnostics.record(
                        "Listener",
                        "sampling ${spots.size} dubtitle spots at ${spots.joinToString { "${it / 1000}s" }} (lang=${selectedAudioLanguage() ?: "auto"})",
                    )
                    feedToSiftEngine = false
                    val spotMaxUs = readSpots(
                        spotsMs = spots,
                        spotMs = DUBTITLE_SPOT_MS,
                        gen = gen,
                        analyzer = an,
                        segmenter = seg,
                        stopEarly = { !wantsDubtitleAudio() },
                    ).maxDecodedUs
                    feedToSiftEngine = true
                    analyzer.reset()
                    val cancelledBySeek = seekGeneration.value != gen && !released.value
                    if (cancelledBySeek && spotMaxUs <= 0L) {
                        // A startup resume-seek cancelled the spot pass before any PCM arrived; retry once settled.
                        dubtitleSpotsSampled.value = false
                    }
                    SiftDiagnostics.record(
                        "Listener",
                        "dubtitle spot pass finished (maxUs=$spotMaxUs, wordsSoFar=$totalWordsHeard${if (cancelledBySeek) ", interruptedBySeek" else ""})",
                    )
                    continue
                }

                if (!needSift && !wantsDubtitleAudio() && !isAutoDubtitleActive()) {
                    siftSleepMs(250L)
                    continue
                }

                val nowUs = playheadUs
                val guided = engine.cuesKnown() && !engine.isListenAll() && !wantsDubtitleAudio() && !isAutoDubtitleActive()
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
                        val maxDecodedUs = readSpots(
                            spotsMs = listOf(winStartUs / 1_000L),
                            spotMs = spotMs,
                            gen = gen,
                            analyzer = an,
                            segmenter = seg,
                        ).maxDecodedUs
                        if (maxDecodedUs < 0L) {
                            anyFailed = true
                            break
                        }
                        if (seekGeneration.value == gen) {
                            coveredUntilUs = max(coveredUntilUs, max(maxDecodedUs, winEndUs - 500_000L))
                        }
                    }
                    if (anyFailed && !released.value && seekGeneration.value == gen) {
                        consecutiveFailures++
                        siftSleepMs(1_500L)
                    } else if (seekGeneration.value == gen) {
                        consecutiveFailures = 0
                    }
                } else {
                    val autoDubNow = isAutoDubtitleActive()
                    val aheadLimit = when {
                        autoDubNow && isPlaying() -> AUTO_DUB_AHEAD_US
                        autoDubNow -> AUTO_DUB_PAUSED_AHEAD_US
                        isPlaying() -> CONTINUOUS_AHEAD_US
                        else -> PAUSED_AHEAD_US
                    }
                    if (coveredUntilUs >= nowUs + aheadLimit) {
                        siftSleepMs(200L)
                        continue
                    }
                    // Overlap by 3 s (or rewind cleanly before any speech still active at the prior
                    // chunk boundary) so VAD and Parakeet NEVER slice a word or double a phrase across chunks.
                    val overlapBase = if (pendingDeferredStartUs != Long.MIN_VALUE) {
                        pendingDeferredStartUs - 600_000L
                    } else {
                        coveredUntilUs - WINDOW_OVERLAP_US
                    }
                    val startUs = max(0L, max(nowUs - 1_500_000L, overlapBase))
                    val spotMs = when {
                        autoDubNow && firstContinuousRead -> INITIAL_AUTO_DUB_SPOT_MS
                        autoDubNow -> AUTO_DUB_SPOT_MS
                        firstContinuousRead -> INITIAL_CONTINUOUS_SPOT_MS
                        else -> CONTINUOUS_SPOT_MS
                    }
                    val outcome = readSpots(
                        spotsMs = listOf(startUs / 1_000L),
                        spotMs = spotMs,
                        gen = gen,
                        analyzer = an,
                        segmenter = seg,
                        deferTrailingSpeech = true,
                    )
                    val maxDecodedUs = outcome.maxDecodedUs
                    if (released.value || seekGeneration.value != gen) continue
                    if (maxDecodedUs >= 0L) {
                        consecutiveFailures = 0
                        firstContinuousRead = false
                        if (coveredFromUs == Long.MAX_VALUE) coveredFromUs = startUs
                        val deferredUs = outcome.deferredSpeechStartUs
                        if (deferredUs != Long.MIN_VALUE && deferredUs > startUs + 2_000_000L) {
                            // Speech was still running at the end of this chunk: hold coveredUntilUs
                            // before that sentence so the next chunk transcribes it uncut.
                            pendingDeferredStartUs = deferredUs
                            coveredUntilUs = max(coveredUntilUs, deferredUs - 200_000L)
                        } else {
                            pendingDeferredStartUs = Long.MIN_VALUE
                            val advanced = if (maxDecodedUs > startUs + 2_000_000L) {
                                maxDecodedUs
                            } else {
                                startUs + spotMs * 1_000L
                            }
                            coveredUntilUs = max(coveredUntilUs, advanced)
                        }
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

    private data class SpotReadOutcome(
        val maxDecodedUs: Long,
        val deferredSpeechStartUs: Long = Long.MIN_VALUE,
    )

    /**
     * Reads [spotsMs] (each up to [spotMs]) through [reader], returning the highest PCM timestamp
     * actually delivered in microseconds (`-1L` on read failure) plus any deferred mid-sentence
     * speech start when [deferTrailingSpeech] avoids clipping at a rolling chunk boundary.
     */
    private fun readSpots(
        spotsMs: List<Long>,
        spotMs: Long,
        gen: Int,
        analyzer: SpeechAnalyzer,
        segmenter: SpeechSegmenter,
        stopEarly: () -> Boolean = { false },
        deferTrailingSpeech: Boolean = false,
    ): SpotReadOutcome {
        analyzer.reset()
        var maxPcmEndUs = 0L
        var deferredSpeechStartUs = Long.MIN_VALUE
        val requestedStartUs = (spotsMs.firstOrNull() ?: 0L) * 1_000L
        fun finishSpotTail() {
            val reachedFullChunk = maxPcmEndUs >= requestedStartUs + spotMs * 1_000L - 1_500_000L
            if (deferTrailingSpeech && reachedFullChunk && !released.value && seekGeneration.value == gen) {
                val cutoffFrame = segmenter.flushOrDeferUnfinished()
                if (cutoffFrame >= 0) {
                    deferredSpeechStartUs = cutoffFrame.toLong() * SpeechTimeline.FRAME_DURATION_US
                }
            } else {
                segmenter.flush()
            }
        }
        val request = AudioSyncSpotRequest(
            url = sourceUrl,
            headers = sourceHeaders,
            spotsMs = spotsMs,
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
                        released.value || seekGeneration.value != gen || stopEarly()

                    override fun onPcm(samples: FloatArray, count: Int, sampleRate: Int, timeUs: Long) {
                        if (released.value || seekGeneration.value != gen || stopEarly()) return
                        if (sampleRate > 0 && count > 0) {
                            val endUs = timeUs + count.toLong() * 1_000_000L / sampleRate
                            if (endUs > maxPcmEndUs) maxPcmEndUs = endUs
                        }
                        analyzer.accept(samples, count, sampleRate, timeUs)
                    }

                    override fun onSpotEnd() {
                        finishSpotTail()
                    }
                },
            )
        }.getOrElse { error ->
            SiftDiagnostics.record("Listener", "spot read exception: ${error.message}")
            log("Sift audio spot read failed: ${error.message}")
            return SpotReadOutcome(-1L)
        }
        finishSpotTail()
        if (result.failure != null && result.sampled == 0) {
            lastReadFailure = result.failure
            SiftDiagnostics.record("Listener", "spot read failed: ${result.failure}")
            log("Sift audio spot read failed: ${result.failure}")
            return SpotReadOutcome(-1L)
        }
        return SpotReadOutcome(maxPcmEndUs, deferredSpeechStartUs)
    }

    private fun processSegment(
        startFrame: Int,
        samples: FloatArray,
        recognizer: SpeechToText,
        forSiftEngine: Boolean,
    ) {
        if (released.value || samples.isEmpty()) return
        val startUs = startFrame.toLong() * SpeechTimeline.FRAME_DURATION_US
        val endUs = startUs + samples.size.toLong() * 1_000_000L / SileroVad.SAMPLE_RATE
        if (forSiftEngine) {
            if (endUs < playheadUs - 2_000_000L) return
            // Skip speech segments already cleanly transcribed inside the previous overlapping chunk.
            if (lastEmittedContinuousEndUs != Long.MIN_VALUE && endUs <= lastEmittedContinuousEndUs + 250_000L) {
                return
            }
            val wantsForSift = engine.wantsSpeech(startUs, endUs)
            val wantsForDubtitle = wantsDubtitleAudio()
            val wantsForAutoDub = isAutoDubtitleActive()
            if (!wantsForSift && !wantsForDubtitle && !wantsForAutoDub) return
        } else if (!wantsDubtitleAudio()) {
            return
        }

        val segDurationMs = samples.size.toLong() * 1_000L / SileroVad.SAMPLE_RATE
        val voice = SiftVoiceProfile.analyze(samples, SileroVad.SAMPLE_RATE)
        val asrHotwords = if (forSiftEngine && isAutoDubtitleActive()) {
            com.nuvio.app.features.sift.dubtitle.AutoDubtitle.currentAsrHotwords()
        } else {
            emptyList()
        }
        val t0 = kotlin.time.TimeSource.Monotonic.markNow()
        val words = runCatching {
            if (asrHotwords.isEmpty()) recognizer.transcribe(samples) else recognizer.transcribe(samples, asrHotwords)
        }.getOrElse { error ->
            log("Sift transcribe failed: ${error.message}")
            return
        }
        val elapsedMs = t0.elapsedNow().inWholeMilliseconds
        if (released.value) return
        totalAsrMs += elapsedMs
        totalAudioMs += segDurationMs

        // Acoustic "listen-back" anti-hallucination gate for short/suspicious bursts (e.g. "hmph" -> "fish"):
        // Re-listen to a slightly shifted/trimmed slice; real words repeat consistently, grunts flip/vanish.
        val suspiciousShort = words.isNotEmpty() && words.size <= 2 &&
            (segDurationMs < 650L || voice.voicedRatio < 0.22f)
        if (suspiciousShort && !forSiftEngine.and(engine.isListening())) {
            val slice = SiftVoiceProfile.shiftedSliceForReCheck(samples, SileroVad.SAMPLE_RATE)
            if (slice != null) {
                val recheck = runCatching { recognizer.transcribe(slice) }.getOrDefault(emptyList())
                if (!SiftVoiceProfile.reCheckConfirms(words.map { it.second }, recheck.map { it.second })) {
                    droppedHallucinations++
                    val droppedText = words.joinToString(" ") { it.second }
                    val secondText = recheck.joinToString(" ") { it.second }
                    if (droppedHallucinations <= 12 || droppedHallucinations % 10 == 0) {
                        SiftDiagnostics.record(
                            "Hallucination",
                            "dropped \"$droppedText\" (${segDurationMs}ms, voiced=${(voice.voicedRatio * 100).toInt()}%, recheck=\"$secondText\")",
                        )
                    }
                    return
                }
            }
        }

        // Detect voice-change speaker turns (e.g. deep male vs young/female voice) so AutoDubtitle
        // never glues Person B's response onto Person A's line.
        if (forSiftEngine && words.isNotEmpty()) {
            val gapSincePrevUs = if (lastVoiceEndUs != Long.MIN_VALUE) startUs - lastVoiceEndUs else Long.MAX_VALUE
            if (gapSincePrevUs in 0L..4_000_000L && SiftVoiceProfile.isDifferentSpeaker(lastVoiceProfile, voice)) {
                speakerBreaksDetected++
                com.nuvio.app.features.sift.dubtitle.AutoDubtitle.recordSpeakerBreak(startUs)
            }
            if (voice.voicedRatio >= 0.18f || voice.pitchHz > 60f) {
                lastVoiceProfile = voice
                lastVoiceEndUs = endUs
            }
        }

        val profanityListening = engine.isListening()
        val rawHeardWords = SiftWordTiming.toHeardWords(
            segmentStartUs = startUs,
            samples = samples,
            words = words,
            matcher = engine.matcher(),
            snapSwears = forSiftEngine && profanityListening,
        )
        // Trim any overlapping leading words that were already emitted by the prior rolling chunk.
        val heardWords = if (
            forSiftEngine &&
            lastEmittedContinuousEndUs != Long.MIN_VALUE &&
            startUs < lastEmittedContinuousEndUs - 150_000L
        ) {
            rawHeardWords.filter { it.startUs >= lastEmittedContinuousEndUs - 150_000L }
        } else {
            rawHeardWords
        }
        if (forSiftEngine) {
            if (endUs > lastEmittedContinuousEndUs) lastEmittedContinuousEndUs = endUs
            if (profanityListening) {
                val bursts = SpeechBursts.find(samples, SileroVad.SAMPLE_RATE, startUs)
                engine.onBursts(bursts)
            }
            if (heardWords.isNotEmpty()) engine.onHeard(heardWords)
        }
        if (heardWords.isNotEmpty()) {
            val prevBucket = totalWordsHeard / 25
            totalWordsHeard += heardWords.size
            if (prevBucket == 0 || totalWordsHeard / 25 > prevBucket) {
                val sample = heardWords.take(4).joinToString(" ") { it.text }
                val rtf = if (totalAudioMs > 0L) (totalAsrMs * 100L / totalAudioMs) else 0L
                SiftDiagnostics.record(
                    "Listener",
                    "heard $totalWordsHeard words (e.g. \"$sample\") · asr=${rtf}%RT dropped=$droppedHallucinations turns=$speakerBreaksDetected",
                )
            }
            onHeardWords(heardWords)
        }
    }

    companion object {
        private const val GUIDED_LOOKAHEAD_US = 90_000_000L
        private const val CUE_MARGIN_US = 2_000_000L
        private const val MERGE_GAP_US = 8_000_000L
        private const val MAX_GUIDED_SPOT_MS = 35_000L
        private const val INITIAL_CONTINUOUS_SPOT_MS = 12_000L
        private const val CONTINUOUS_SPOT_MS = 25_000L
        private const val INITIAL_AUTO_DUB_SPOT_MS = 18_000L
        private const val AUTO_DUB_SPOT_MS = 30_000L
        private const val WINDOW_OVERLAP_US = 3_000_000L
        private const val CONTINUOUS_AHEAD_US = 22_000_000L
        private const val PAUSED_AHEAD_US = 12_000_000L
        private const val AUTO_DUB_AHEAD_US = 50_000_000L
        private const val AUTO_DUB_PAUSED_AHEAD_US = 30_000_000L
        private const val DUBTITLE_SPOT_MS = 10_000L
        private const val MAX_WINDOW_BYTES = 10_000_000_000L
        private const val MAX_CONSECUTIVE_FAILURES = 4

        /**
         * Picks 4 dialogue-likely spots scattered across the video, skipping opening songs (0..12%)
         * and ending credits (85%+).
         */
        internal fun planDubtitleSpots(durationMs: Long): List<Long> {
            if (durationMs <= 60_000L) {
                return listOf(150_000L, 360_000L, 600_000L, 840_000L)
            }
            val fractions = doubleArrayOf(0.16, 0.36, 0.56, 0.74)
            return fractions
                .map { f -> (durationMs * f).toLong().coerceIn(20_000L, (durationMs - 15_000L).coerceAtLeast(20_000L)) }
                .distinct()
        }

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
