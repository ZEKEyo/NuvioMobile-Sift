package com.nuvio.app.features.sift

import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.min
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Thread-safe set of media-time ranges (microseconds) to mute. Overlapping ranges are merged.
 * Lock-free reads via a volatile sorted flat [LongArray] (`[start0, end0, start1, end1, ...]`).
 */
class MuteSchedule {
    private val lock = SynchronizedObject()
    private val sources = HashMap<String, List<LongRange>>()
    private val allowed = HashMap<String, LongRange>()

    @Volatile
    private var flatRanges: LongArray = EMPTY_RANGES

    @Volatile
    var version: Long = 0L
        private set

    private var anonymous = 0L

    /** Adds a range that is never replaced by source key. */
    fun add(startUs: Long, endUs: Long) {
        if (endUs <= startUs) return
        synchronized(lock) {
            sources["anon:${anonymous++}"] = listOf(startUs until endUs)
            rebuildLocked()
        }
    }

    /** Sets (replacing) the ranges of one source key. */
    fun set(key: String, ranges: List<LongRange>) {
        synchronized(lock) {
            val valid = ranges.filter { it.last >= it.first }
            if (valid.isEmpty()) sources.remove(key) else sources[key] = valid
            rebuildLocked()
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            if (sources.remove(key) != null) rebuildLocked()
        }
    }

    /** Keeps [startUs, endUs) audible even if a mute covers it. */
    fun allow(key: String, startUs: Long, endUs: Long) {
        if (endUs <= startUs) return
        synchronized(lock) {
            allowed[key] = startUs until endUs
            rebuildLocked()
        }
    }

    fun has(key: String): Boolean = synchronized(lock) { sources.containsKey(key) }

    /** Lock-free check whether [timeUs] falls inside any muted range. */
    fun isMuted(timeUs: Long): Boolean {
        val r = flatRanges
        val n = r.size ushr 1
        if (n == 0) return false
        var lo = 0
        var hi = n - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = r[mid shl 1]
            if (timeUs < s) {
                hi = mid - 1
            } else if (timeUs >= r[(mid shl 1) + 1]) {
                lo = mid + 1
            } else {
                return true
            }
        }
        return false
    }

    /** Muted ranges overlapping [fromUs, toUs), clipped to it. Lock-free & zero-alloc when empty. */
    fun overlapping(fromUs: Long, toUs: Long): List<LongRange> {
        val r = flatRanges
        val n = r.size ushr 1
        if (n == 0 || toUs <= fromUs) return emptyList()
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (r[(mid shl 1) + 1] <= fromUs) lo = mid + 1 else hi = mid
        }
        if (lo >= n || r[lo shl 1] >= toUs) return emptyList()
        val out = ArrayList<LongRange>(2)
        for (i in lo until n) {
            val s = r[i shl 1]
            if (s >= toUs) break
            val e = r[(i shl 1) + 1]
            if (e > fromUs) {
                val clippedStart = max(fromUs, s)
                val clippedEnd = min(toUs, e)
                if (clippedEnd > clippedStart) out.add(clippedStart until clippedEnd)
            }
        }
        return out
    }

    /**
     * Snapshot of all merged muted ranges in milliseconds (`[start0Ms, end0Ms, ...]`)
     * for pushing to native players (iOS MPVKit high-precision timer).
     */
    fun snapshotRangesMs(): LongArray {
        val r = flatRanges
        if (r.isEmpty()) return EMPTY_RANGES
        val out = LongArray(r.size)
        for (i in r.indices) {
            out[i] = r[i] / 1_000L
        }
        return out
    }

    fun clear() {
        synchronized(lock) {
            sources.clear()
            allowed.clear()
            flatRanges = EMPTY_RANGES
            version++
        }
    }

    val size: Int
        get() = flatRanges.size ushr 1

    val isEmpty: Boolean
        get() = flatRanges.isEmpty()

    private fun rebuildLocked() {
        val all = ArrayList<Pair<Long, Long>>()
        for (list in sources.values) {
            for (r in list) {
                val endExcl = r.last + 1L
                if (endExcl > r.first) all.add(r.first to endExcl)
            }
        }
        if (all.isEmpty()) {
            flatRanges = EMPTY_RANGES
            version++
            return
        }
        all.sortBy { it.first }
        var merged = ArrayList<Pair<Long, Long>>(all.size)
        var curStart = all[0].first
        var curEnd = all[0].second
        for (i in 1 until all.size) {
            val (s, e) = all[i]
            if (s <= curEnd) {
                curEnd = max(curEnd, e)
            } else {
                merged.add(curStart to curEnd)
                curStart = s
                curEnd = e
            }
        }
        merged.add(curStart to curEnd)

        for (a in allowed.values) {
            merged = subtract(merged, a.first, a.last + 1L)
        }
        if (merged.isEmpty()) {
            flatRanges = EMPTY_RANGES
        } else {
            val flat = LongArray(merged.size * 2)
            for (i in merged.indices) {
                flat[i shl 1] = merged[i].first
                flat[(i shl 1) + 1] = merged[i].second
            }
            flatRanges = flat
        }
        version++
    }

    private fun subtract(input: ArrayList<Pair<Long, Long>>, from: Long, to: Long): ArrayList<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>(input.size)
        for ((s, e) in input) {
            if (e <= from || s >= to) {
                out.add(s to e)
            } else {
                if (s < from) out.add(s to from)
                if (e > to) out.add(to to e)
            }
        }
        return out
    }

    private companion object {
        val EMPTY_RANGES = LongArray(0)
    }
}
