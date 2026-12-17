package com.nuvio.app.features.audiosync.asr

import com.nuvio.app.features.audiosync.SileroVad
import com.nuvio.app.features.audiosync.SpeechAnalyzer
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Cuts the analysed 16 kHz audio into speech segments using the Silero probabilities that are
 * already being computed, so the recogniser only ever sees dialogue: no silence, music-only
 * stretches or effects. Segments are at most [MAX_SEGMENT_FRAMES] long so words come back quickly.
 * Speech still running when the audio breaks off (a sampled spot ends, a seek) is handed on as it
 * is rather than dropped: its words are as good as any other.
 */
internal class SpeechSegmenter(
    private val speechThreshold: Float = SPEECH_THRESHOLD,
    private val onsetThreshold: Float = speechThreshold,
    private val prerollFrames: Int = PREROLL_FRAMES,
    private val tailFrames: Int = TAIL_FRAMES,
    private val hangoverFrames: Int = HANGOVER_FRAMES,
    private val minSpeechFrames: Int = MIN_SPEECH_FRAMES,
    private val maxSegmentFrames: Int = MAX_SEGMENT_FRAMES,
    private val onSegment: (startFrame: Int, samples: FloatArray) -> Unit,
) : SpeechAnalyzer.ChunkListener {
    constructor(onSegment: (startFrame: Int, samples: FloatArray) -> Unit) : this(
        speechThreshold = SPEECH_THRESHOLD,
        onsetThreshold = SPEECH_THRESHOLD,
        prerollFrames = PREROLL_FRAMES,
        tailFrames = TAIL_FRAMES,
        hangoverFrames = HANGOVER_FRAMES,
        minSpeechFrames = MIN_SPEECH_FRAMES,
        maxSegmentFrames = MAX_SEGMENT_FRAMES,
        onSegment = onSegment,
    )
    private val chunk = SileroVad.CHUNK_SAMPLES
    private val preroll = ArrayDeque<FloatArray>()
    private var buffer = FloatArray(0)
    private var bufferFrames = 0
    private var inSpeech = false
    private var startFrame = 0
    private var lastSpeechFrame = 0
    private var expectedFrame = Int.MIN_VALUE
    private val lock = SynchronizedObject()

    override fun onChunk(frame: Int, chunk: FloatArray, probability: Float) {
        synchronized(lock) { onChunkLocked(frame, chunk, probability) }
    }

    private fun onChunkLocked(frame: Int, chunk: FloatArray, probability: Float) {
        if (frame != expectedFrame) flushPending()
        expectedFrame = frame + 1
        if (!inSpeech) {
            if (probability >= onsetThreshold) {
                inSpeech = true
                startFrame = frame - preroll.size
                lastSpeechFrame = frame
                bufferFrames = 0
                preroll.forEach(::append)
                preroll.clear()
                append(chunk)
            } else {
                preroll.addLast(chunk.copyOf())
                if (preroll.size > prerollFrames) preroll.removeFirst()
            }
            return
        }
        append(chunk)
        if (probability >= speechThreshold) lastSpeechFrame = frame
        val softPauseCut = bufferFrames >= (maxSegmentFrames * 3 / 4) && (frame - lastSpeechFrame >= 3)
        if (frame - lastSpeechFrame > hangoverFrames || softPauseCut || bufferFrames >= maxSegmentFrames) finish()
    }

    override fun onReset() = synchronized(lock) { flushPending() }

    /** The audio ends here (e.g. sampling is done): hands on the speech in progress. */
    fun flush() = synchronized(lock) { flushPending() }

    /**
     * Ends a rolling chunk without emitting speech still in progress at the chunk boundary,
     * returning the unfinished segment's `startFrame` (or `-1` if currently silent) so the
     * listener can rewind the next overlapping chunk before that sentence and transcribe it whole.
     */
    fun flushOrDeferUnfinished(): Int = synchronized(lock) {
        val cutoff = if (inSpeech) startFrame else -1
        discard()
        cutoff
    }

    private fun flushPending() {
        if (inSpeech) finish()
        discard()
    }

    private fun finish() {
        val keepFrames = (lastSpeechFrame - startFrame + 1 + tailFrames).coerceAtMost(bufferFrames)
        val speechFrames = lastSpeechFrame - startFrame + 1 - prerollFrames
        if (speechFrames >= minSpeechFrames) {
            onSegment(startFrame, buffer.copyOf(keepFrames * chunk))
        }
        inSpeech = false
        bufferFrames = 0
        preroll.clear()
    }

    private fun discard() {
        inSpeech = false
        bufferFrames = 0
        preroll.clear()
        expectedFrame = Int.MIN_VALUE
    }

    private fun append(samples: FloatArray) {
        val required = (bufferFrames + 1) * chunk
        if (buffer.size < required) buffer = buffer.copyOf(maxOf(required, buffer.size * 2))
        samples.copyInto(buffer, bufferFrames * chunk, 0, chunk)
        bufferFrames++
    }

    companion object {
        private const val SPEECH_THRESHOLD = 0.5f
        private const val PREROLL_FRAMES = 3
        private const val TAIL_FRAMES = 4
        private const val HANGOVER_FRAMES = 8
        private const val MIN_SPEECH_FRAMES = 6
        /** 14 s hard cap (soft-cuts on the first >=96 ms micro-pause after 10.5 s). */
        private const val MAX_SEGMENT_FRAMES = 438
    }
}
