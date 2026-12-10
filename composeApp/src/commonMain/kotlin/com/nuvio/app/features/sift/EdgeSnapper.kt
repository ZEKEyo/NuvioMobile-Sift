package com.nuvio.app.features.sift

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Moves a word's rough edges (from the recogniser's timestamps) onto the short quiet gaps
 * separating spoken words, so a mute starts and stops cleanly between words.
 */
object EdgeSnapper {
    const val FRAME_MS = 10
    const val OUTSIDE_US = 220_000L
    const val INSIDE_US = 70_000L
    const val START_INSIDE_US = 10_000L
    const val GAP_RATIO = 0.35

    data class SnappedEdges(
        val startUs: Long,
        val endUs: Long,
        val exact: Boolean,
    )

    fun snap(
        samples: FloatArray,
        sampleRate: Int,
        segStartUs: Long,
        startUs: Long,
        endUs: Long,
        limitStartUs: Long,
        limitEndUs: Long,
        minEndUs: Long = Long.MIN_VALUE,
    ): SnappedEdges {
        if (sampleRate <= 0 || endUs <= startUs) return SnappedEdges(startUs, endUs, false)
        val frame = sampleRate * FRAME_MS / 1000
        if (frame <= 0) return SnappedEdges(startUs, endUs, false)
        val frames = samples.size / frame
        if (frames < 3) return SnappedEdges(startUs, endUs, false)

        val rms = DoubleArray(frames)
        for (f in 0 until frames) {
            var sum = 0.0
            val base = f * frame
            for (i in base until base + frame) {
                val s = samples[i].toDouble()
                sum += s * s
            }
            rms[f] = sqrt(sum / frame)
        }
        val wordFrom = frameAt(startUs, segStartUs, frames)
        val wordTo = frameAt(endUs, segStartUs, frames)
        var levelSum = 0.0
        var n = 0
        for (f in wordFrom..wordTo) {
            levelSum += rms[f]
            n++
        }
        val level = if (n > 0) levelSum / n else 0.0
        if (level <= 1e-6) return SnappedEdges(startUs, endUs, false)

        var newStart = startUs
        var newEnd = endUs
        var startFound = false
        var endFound = false

        val s0 = frameAt(max(startUs - OUTSIDE_US, limitStartUs), segStartUs, frames)
        val s1 = frameAt(startUs + START_INSIDE_US, segStartUs, frames)
        val bestStart = quietest(rms, s0, s1)
        if (bestStart >= 0 && rms[bestStart] < level * GAP_RATIO) {
            newStart = segStartUs + (bestStart + 1).toLong() * FRAME_MS * 1000L
            startFound = true
        }

        val e0 = frameAt(max(endUs - INSIDE_US, minEndUs), segStartUs, frames)
        val e1 = frameAt(min(endUs + OUTSIDE_US, limitEndUs), segStartUs, frames)
        val bestEnd = quietest(rms, e0, e1)
        if (bestEnd >= 0 && rms[bestEnd] < level * GAP_RATIO) {
            newEnd = segStartUs + bestEnd.toLong() * FRAME_MS * 1000L
            endFound = true
        }

        if (newEnd <= newStart) return SnappedEdges(startUs, endUs, false)
        return SnappedEdges(newStart, newEnd, startFound && endFound)
    }

    private fun frameAt(us: Long, segStartUs: Long, frames: Int): Int {
        val f = (us - segStartUs) / (FRAME_MS * 1000L)
        return f.coerceIn(0L, (frames - 1).toLong()).toInt()
    }

    private fun quietest(rms: DoubleArray, from: Int, to: Int): Int {
        var best = -1
        val upper = min(to, rms.lastIndex)
        for (f in from..upper) {
            if (best < 0 || rms[f] < rms[best]) best = f
        }
        return best
    }
}
