package com.nuvio.app.features.sift

import kotlin.math.sqrt

/**
 * Splits speech audio into bursts of sound (roughly one per word), separated by short quiet gaps.
 * Used when the recogniser can't make out a line (shouting, a crowd): the swear is placed on the
 * burst at its position in the line instead of a rough guess from text.
 */
object SpeechBursts {
    const val FRAME_MS = 10
    const val QUIET_RATIO = 0.30
    const val MIN_BURST_US = 60_000L
    const val MIN_GAP_US = 30_000L

    /** Returns `[startUs, endUs)` bursts on the media timeline. */
    fun find(samples: FloatArray, sampleRate: Int, segStartUs: Long): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        if (sampleRate <= 0) return out
        val frame = sampleRate * FRAME_MS / 1000
        if (frame <= 0) return out
        val frames = samples.size / frame
        if (frames < 3) return out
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
        val sorted = rms.copyOf().apply { sort() }
        val loud = sorted[(sorted.size * 0.9).toInt().coerceIn(0, sorted.lastIndex)]
        if (loud <= 1e-6) return out
        val quiet = loud * QUIET_RATIO
        val frameUs = FRAME_MS * 1000L
        var start = -1
        var lastLoud = -1
        for (f in 0 until frames) {
            if (rms[f] >= quiet) {
                if (start < 0) {
                    start = f
                } else if ((f - lastLoud - 1) * frameUs >= MIN_GAP_US) {
                    add(out, start, lastLoud, segStartUs, frameUs)
                    start = f
                }
                lastLoud = f
            }
        }
        if (start >= 0) add(out, start, lastLoud, segStartUs, frameUs)
        return out
    }

    private fun add(
        out: MutableList<Pair<Long, Long>>,
        from: Int,
        to: Int,
        segStartUs: Long,
        frameUs: Long,
    ) {
        val s = segStartUs + from * frameUs
        val e = segStartUs + (to + 1) * frameUs
        if (e - s >= MIN_BURST_US) out.add(s to e)
    }
}
