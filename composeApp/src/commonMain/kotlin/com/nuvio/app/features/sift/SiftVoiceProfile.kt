package com.nuvio.app.features.sift

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Lightweight on-device acoustic voice profiler & anti-hallucination helper (<1 ms per segment).
 *
 * 1. Estimates fundamental pitch (F0 in 80..420 Hz) and zero-crossing timbre from 16 kHz PCM
 *    so [com.nuvio.app.features.sift.dubtitle.AutoDubtitle] detects speaker changes (Person A ->
 *    Person B) and never glues two different characters into one sentence.
 * 2. Computes voiced speech energy & harmonicity to flag short grunt/noise segments for
 *    second-pass "listen-back" verification.
 */
internal object SiftVoiceProfile {
    data class Fingerprint(
        val pitchHz: Float, // 0f if unvoiced/noisy
        val zcr: Float,     // zero-crossing rate (timbre/brightness)
        val rms: Float,     // loudness
        val voicedRatio: Float, // fraction of 30 ms frames with clear vocal pitch/energy
    )

    fun analyze(samples: FloatArray, sampleRate: Int = 16_000): Fingerprint {
        if (samples.size < sampleRate / 10) return Fingerprint(0f, 0f, 0f, 0f)
        var energySum = 0.0
        var crossings = 0
        for (i in samples.indices) {
            val s = samples[i]
            energySum += s * s
            if (i > 0 && ((s >= 0f) != (samples[i - 1] >= 0f))) crossings++
        }
        val rms = sqrt(energySum / samples.size).toFloat()
        val zcr = crossings.toFloat() / samples.size.coerceAtLeast(1)
        if (rms < 0.008f) return Fingerprint(0f, zcr, rms, 0f)

        // Slide 40 ms windows (step 40 ms) and collect voiced F0 estimates via autocorrelation.
        val winSize = (sampleRate * 40) / 1000 // 640 samples
        val minLag = sampleRate / 420          // ~38 samples (420 Hz)
        val maxLag = sampleRate / 80           // 200 samples (80 Hz)
        val pitches = ArrayList<Float>()
        var totalFrames = 0
        var voicedFrames = 0

        var start = 0
        while (start + winSize <= samples.size) {
            totalFrames++
            var frameEnergy = 0.0
            for (i in start until start + winSize) {
                val v = samples[i]
                frameEnergy += v * v
            }
            val frameRms = sqrt(frameEnergy / winSize)
            if (frameRms > rms * 0.35 && frameRms > 0.012) {
                var bestLag = -1
                var bestCorr = 0.0
                var lag = minLag
                while (lag <= maxLag) {
                    var dot = 0.0
                    var e1 = 0.0
                    var e2 = 0.0
                    val limit = start + winSize - lag
                    var i = start
                    while (i < limit) {
                        val a = samples[i]
                        val b = samples[i + lag]
                        dot += a * b
                        e1 += a * a
                        e2 += b * b
                        i += 2 // 2x stride keeps cost <0.5 ms per segment
                    }
                    val denom = sqrt(e1 * e2)
                    if (denom > 1e-6) {
                        val corr = dot / denom
                        if (corr > bestCorr) {
                            bestCorr = corr
                            bestLag = lag
                        }
                    }
                    lag += 2
                }
                if (bestLag > 0 && bestCorr >= 0.42) {
                    voicedFrames++
                    pitches.add(sampleRate.toFloat() / bestLag)
                }
            }
            start += winSize
        }

        val medianPitch = if (pitches.isNotEmpty()) {
            pitches.sort()
            pitches[pitches.size / 2]
        } else {
            0f
        }
        val voicedRatio = if (totalFrames > 0) voicedFrames.toFloat() / totalFrames else 0f
        return Fingerprint(medianPitch, zcr, rms, voicedRatio)
    }

    /** True when two adjacent speech segments sound like different speakers (e.g. Netero vs Gon/Killua). */
    fun isDifferentSpeaker(prev: Fingerprint?, curr: Fingerprint): Boolean {
        if (prev == null) return false
        if (prev.pitchHz > 60f && curr.pitchHz > 60f) {
            val ratio = if (prev.pitchHz > curr.pitchHz) prev.pitchHz / curr.pitchHz else curr.pitchHz / prev.pitchHz
            if (ratio >= 1.24f) return true
            if (ratio >= 1.15f && abs(prev.zcr - curr.zcr) >= 0.045f) return true
        }
        if (abs(prev.zcr - curr.zcr) >= 0.085f && prev.voicedRatio >= 0.25f && curr.voicedRatio >= 0.25f) {
            return true
        }
        return false
    }

    /**
     * Slices a slightly shifted/trimmed interior window for second-pass "listen-back" verification
     * of suspicious short bursts (e.g. a grunt misheard as "fish" or "A.").
     */
    fun shiftedSliceForReCheck(samples: FloatArray, sampleRate: Int = 16_000): FloatArray? {
        val trimFront = (sampleRate * 55) / 1000 // +55 ms shift
        val trimBack = (sampleRate * 35) / 1000  // -35 ms tail trim
        if (samples.size <= trimFront + trimBack + sampleRate / 12) return null
        return samples.copyOfRange(trimFront, samples.size - trimBack)
    }

    /** True when second-pass transcription confirms at least one meaningful word from the first pass. */
    fun reCheckConfirms(firstWords: List<String>, secondWords: List<String>): Boolean {
        if (secondWords.isEmpty()) return false
        val firstNorm = firstWords.map(::normAlpha).filter { it.isNotEmpty() }.toSet()
        val secondNorm = secondWords.map(::normAlpha).filter { it.isNotEmpty() }.toSet()
        if (firstNorm.isEmpty() || secondNorm.isEmpty()) return false
        return firstNorm.any { it in secondNorm }
    }

    private fun normAlpha(s: String): String =
        buildString(s.length) { for (c in s) if (c.isLetter()) append(c.lowercaseChar()) }
}
