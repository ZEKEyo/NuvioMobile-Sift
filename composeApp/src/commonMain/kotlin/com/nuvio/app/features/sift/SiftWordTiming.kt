package com.nuvio.app.features.sift

import com.nuvio.app.features.audiosync.SileroVad

/**
 * Converts speech-recogniser `(offsetSeconds, text)` pairs into timed [HeardWord] spans,
 * snapping swear boundaries onto local quiet gaps via [EdgeSnapper].
 */
internal object SiftWordTiming {
    private const val MAX_WORD_US = 700_000L
    private const val NEXT_WORD_GUARD_US = 60_000L
    private const val TYPICAL_WORD_BASE_US = 150_000L
    private const val TYPICAL_WORD_PER_LETTER_US = 55_000L

    fun toHeardWords(
        segmentStartUs: Long,
        samples: FloatArray,
        words: List<Pair<Double, String>>,
        matcher: ProfanityMatcher,
        snapSwears: Boolean = true,
        sampleRate: Int = SileroVad.SAMPLE_RATE,
    ): List<HeardWord> {
        if (words.isEmpty() || samples.isEmpty() || sampleRate <= 0) return emptyList()
        val segEndUs = segmentStartUs + samples.size.toLong() * 1_000_000L / sampleRate
        return words.mapIndexed { index, (seconds, text) ->
            val start = segmentStartUs + (seconds * 1_000_000.0).toLong()
            val nextStart = words.getOrNull(index + 1)?.let { segmentStartUs + (it.first * 1_000_000.0).toLong() }
            val beforeNext = nextStart?.let { it - NEXT_WORD_GUARD_US } ?: segEndUs
            val typical = start + TYPICAL_WORD_BASE_US + text.count(Char::isLetter) * TYPICAL_WORD_PER_LETTER_US
            val end = minOf(beforeNext, typical, start + MAX_WORD_US, segEndUs).coerceAtLeast(start + 80_000L)
            if (snapSwears && matcher.isSwearWord(text)) {
                val prevEnd = words.getOrNull(index - 1)?.let {
                    segmentStartUs + (it.first * 1_000_000.0).toLong() + 80_000L
                }
                val minEnd = minOf(start + (typical - start) * 3 / 4, beforeNext)
                val snapped = EdgeSnapper.snap(
                    samples = samples,
                    sampleRate = sampleRate,
                    segStartUs = segmentStartUs,
                    startUs = start,
                    endUs = end,
                    limitStartUs = prevEnd ?: Long.MIN_VALUE,
                    limitEndUs = nextStart ?: Long.MAX_VALUE,
                    minEndUs = minEnd,
                )
                HeardWord(snapped.startUs, snapped.endUs, text, snapped.exact)
            } else {
                HeardWord(start, end, text)
            }
        }
    }
}
