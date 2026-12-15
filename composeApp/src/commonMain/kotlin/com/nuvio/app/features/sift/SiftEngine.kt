package com.nuvio.app.features.sift

import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Sift word-exact muting decision engine, ported from NuvioTV-Sift's SiftEngine.java
 * into pure Kotlin Multiplatform (`commonMain`).
 *
 * Modes:
 * - listening off: lines with swears are muted whole (or just the addon's marked span).
 * - listening, guided: only speech around lines with swears is transcribed; each swear is placed
 *   by aligning the line's words with the heard words ([WordLocator]).
 * - listening, everything: all speech is transcribed and every heard swear is muted, even ones
 *   the subtitles leave out; lines are still used to place swears the recogniser mishears.
 */
class SiftEngine {
    val schedule = MuteSchedule()

    private val lock = SynchronizedObject()

    @Volatile
    private var matcher: ProfanityMatcher = ProfanityMatcher.standard()

    @Volatile
    private var listening: Boolean = true

    @Volatile
    private var listenAll: Boolean = false

    @Volatile
    private var padUs: Long = 120_000L

    @Volatile
    private var noisySafe: Boolean = true

    private var rawCues: List<CleanCue>? = null
    private var subtitleDelayUs: Long = 0L
    private var flagged: List<CleanCue> = emptyList()
    private var resolved: BooleanArray = BooleanArray(0)
    private var guessed: BooleanArray = BooleanArray(0)

    @Volatile
    private var lastPlayheadUs: Long = Long.MIN_VALUE

    private var cuesKnownFlag: Boolean = false

    // Sorted ascending by startUs (maintained on insert & pruned behind playhead).
    private val heard = ArrayList<HeardWord>()
    private val heardByStart = HashMap<Long, HeardWord>()
    private val bursts = ArrayList<Pair<Long, Long>>()

    private var located = 0
    private var fallbacks = 0
    private var heardSwears = 0

    @Volatile
    private var lastHeardEndUs: Long = Long.MIN_VALUE

    @Volatile
    var logger: ((String) -> Unit)? = null

    private fun log(line: String) {
        logger?.invoke(line)
    }

    fun setOptions(matcher: ProfanityMatcher, listening: Boolean, listenAll: Boolean, padMs: Long) {
        this.matcher = matcher
        this.listening = listening
        this.listenAll = listenAll
        this.padUs = max(0L, padMs) * 1000L
    }

    fun setNoisySafe(noisySafe: Boolean) {
        this.noisySafe = noisySafe
    }

    fun matcher(): ProfanityMatcher = matcher

    fun isListening(): Boolean = listening

    fun isListenAll(): Boolean = listenAll

    /** The selected subtitle's lines are known in advance (`null` when not known, e.g. built-in). */
    fun setCues(cues: List<CleanCue>?) {
        synchronized(lock) {
            rawCues = cues
            rebuildCuesLocked()
        }
    }

    /** Shifts loaded subtitle cue timestamps by [delayMs] (matching mpv's `sub-delay`). */
    fun setSubtitleDelayMs(delayMs: Int) {
        val nextUs = delayMs.toLong() * 1_000L
        synchronized(lock) {
            if (subtitleDelayUs == nextUs) return
            subtitleDelayUs = nextUs
            if (rawCues != null) rebuildCuesLocked()
        }
    }

    private fun rebuildCuesLocked() {
        val cues = rawCues
        if (cues == null) {
            cuesKnownFlag = false
            clearLineMutesLocked()
            flagged = emptyList()
            resolved = BooleanArray(0)
            guessed = BooleanArray(0)
            return
        }
        val shift = subtitleDelayUs
        val shifted = if (shift == 0L) {
            cues
        } else {
            cues.map { c ->
                val s = max(0L, c.startUs + shift)
                val e = max(s + 1L, c.endUs + shift)
                val spans = c.markerSpans.map { r ->
                    val rs = max(0L, r.first + shift)
                    val re = max(rs, r.last + shift)
                    rs..re
                }
                CleanCue(s, e, c.text, spans)
            }
        }
        val f = shifted
            .filter { matcher.contains(it.text) || it.markerSpans.isNotEmpty() }
            .sortedBy { it.startUs }
        clearLineMutesLocked()
        flagged = f
        resolved = BooleanArray(f.size)
        guessed = BooleanArray(f.size)
        cuesKnownFlag = true
    }

    fun cuesKnown(): Boolean = synchronized(lock) { cuesKnownFlag }

    /** Upcoming flagged swear cues starting within `[fromUs, toUs]` that aren't resolved yet. */
    fun upcomingFlaggedCues(fromUs: Long, toUs: Long): List<CleanCue> = synchronized(lock) {
        if (!cuesKnownFlag) return emptyList()
        val out = ArrayList<CleanCue>()
        for (i in flagged.indices) {
            val c = flagged[i]
            if (c.startUs > toUs) break
            if (!resolved[i] && c.endUs >= fromUs) out.add(c)
        }
        out
    }

    /** Whether speech in `[startUs, endUs]` should be transcribed. */
    fun wantsSpeech(startUs: Long, endUs: Long): Boolean {
        if (!listening) return false
        synchronized(lock) {
            if (listenAll || !cuesKnownFlag) return true
            for (i in flagged.indices) {
                val c = flagged[i]
                if (c.startUs - 1_500_000L >= endUs) break
                if (!resolved[i] && c.endUs + 1_500_000L > startUs) return true
            }
            return false
        }
    }

    /** Whether audio at [timeUs] needs decoding at all. */
    fun wantsAudioAt(timeUs: Long): Boolean {
        if (!listening) return false
        synchronized(lock) {
            if (listenAll || !cuesKnownFlag) return true
            for (i in flagged.indices) {
                val c = flagged[i]
                if (c.startUs - 3_000_000L >= timeUs) break
                if (!resolved[i] && c.endUs + 2_000_000L > timeUs) return true
            }
            return false
        }
    }

    /** Speech overlapping a line with an undecided swear: transcribe it before anything else. */
    fun isPriority(startUs: Long, endUs: Long): Boolean = synchronized(lock) {
        for (i in flagged.indices) {
            val c = flagged[i]
            if (c.startUs - 1_000_000L >= endUs) break
            if (!resolved[i] && c.endUs + 1_000_000L > startUs) return true
        }
        false
    }

    /** Swear words the subtitles say are spoken in or near `[startUs, endUs]`. */
    fun expectedSwears(startUs: Long, endUs: Long): List<String> {
        val out = ArrayList<String>()
        synchronized(lock) {
            if (!cuesKnownFlag) return out
            for (c in flagged) {
                if (c.startUs - 1_000_000L >= endUs) break
                if (c.endUs + 1_000_000L <= startUs) continue
                val plain = CleanCue.stripTags(c.text).replace(ProfanityMatcher.MUTE_MARK.toString(), "")
                for (range in matcher.find(plain)) {
                    val word = plain.substring(range.first, range.last + 1)
                    if (word.all { it.isLetter() || it == '\'' || it == ' ' } && word !in out) {
                        out.add(word)
                    }
                }
            }
        }
        return out
    }

    fun transcribedAheadUs(playheadUs: Long): Long {
        val last = lastHeardEndUs
        return if (last == Long.MIN_VALUE) Long.MIN_VALUE else last - playheadUs
    }

    /** Words heard in one speech segment. Heard swears are muted directly; nearby lines are retried. */
    fun onHeard(words: List<HeardWord>) {
        if (words.isEmpty()) return
        var last = Long.MIN_VALUE
        synchronized(lock) {
            for (w in words) {
                insertHeardLocked(w)
                last = max(last, w.endUs)
                lastHeardEndUs = max(lastHeardEndUs, w.endUs)
                if (listening && matcher.isSwearWord(w.text)) {
                    val range = (w.startUs - leadPad(w)) until (w.endUs + tailPad(w))
                    schedule.set("heard:${w.startUs / 50_000L}", listOf(range))
                    heardSwears++
                    log("heard swear ${clock(w.startUs)}-${clock(w.endUs)} \"${matcher.censor(w.text)}\"")
                }
            }
            if (listening) {
                for (i in flagged.indices) {
                    val c = flagged[i]
                    if (!resolved[i] && c.startUs <= last && c.endUs > lastPlayheadUs) {
                        resolveLocked(i, force = false)
                    }
                }
            }
        }
    }

    fun onBursts(found: List<Pair<Long, Long>>) {
        if (found.isEmpty()) return
        synchronized(lock) {
            bursts.addAll(found)
            bursts.sortBy { it.first }
        }
    }

    /** Called regularly with the playhead: lines about to start get decided, using fallback if needed. */
    fun tick(playheadUs: Long) {
        synchronized(lock) {
            lastPlayheadUs = playheadUs
            for (i in flagged.indices) {
                if (resolved[i]) continue
                val c = flagged[i]
                if (c.startUs - playheadUs > DECISION_LEAD_US) break
                if (c.endUs < playheadUs) {
                    resolved[i] = true
                    continue
                }
                if (!guessed[i]) resolveLocked(i, force = true)
            }
            val cutUs = playheadUs - KEEP_HEARD_US
            if (heard.isNotEmpty() && heard.first().startUs < cutUs) {
                val keepFrom = heard.indexOfFirst { it.startUs >= cutUs }
                if (keepFrom < 0) {
                    heard.clear()
                    heardByStart.clear()
                } else if (keepFrom > 0) {
                    for (k in 0 until keepFrom) heardByStart.remove(heard[k].startUs)
                    heard.subList(0, keepFrom).clear()
                }
            }
            if (bursts.isNotEmpty() && bursts.first().first < cutUs) {
                val keepFrom = bursts.indexOfFirst { it.first >= cutUs }
                if (keepFrom < 0) bursts.clear() else if (keepFrom > 0) bursts.subList(0, keepFrom).clear()
            }
        }
    }

    /** After a seek, lines ahead are decided again from fresh audio. */
    fun onSeek(playheadUs: Long) {
        synchronized(lock) {
            lastHeardEndUs = Long.MIN_VALUE
            lastPlayheadUs = playheadUs
            for (i in flagged.indices) {
                if (flagged[i].endUs >= playheadUs) {
                    if (guessed[i]) schedule.remove(lineKey(i))
                    resolved[i] = false
                    guessed[i] = false
                }
            }
        }
    }

    /**
     * A line just appeared on screen and its lines were not known ahead (built-in subtitles).
     * @return true when the whole line should be muted until it changes (the swear could not be placed)
     */
    fun onVisibleLine(text: String?, playheadUs: Long): Boolean {
        if (text.isNullOrEmpty()) return false
        val marked = text.contains(ProfanityMatcher.MUTE_MARK)
        val plain = text.replace(ProfanityMatcher.MUTE_MARK.toString(), "")
        synchronized(lock) {
            if (cuesKnownFlag) return marked && !listening
            if (!matcher.contains(plain)) return marked
            if (listening) {
                val spans = WordLocator.locate(plain, playheadUs - 300_000L, Long.MIN_VALUE, heard, matcher)
                if (!spans.isNullOrEmpty()) {
                    var anyAhead = false
                    for ((s, e) in spans) {
                        val w = heardByStart[s]
                        val mutedEnd = e + tailPad(w)
                        schedule.add(s - leadPad(w), mutedEnd)
                        if (mutedEnd > playheadUs) anyAhead = true
                    }
                    located++
                    log("placed in shown line \"${matcher.censor(plain)}\"")
                    if (anyAhead) return false
                }
            }
            fallbacks++
            val estEnd = playheadUs + max(1_500_000L, CleanCue.stripTags(plain).length * 1_000_000L / 14)
            if (estEnd - playheadUs > SHORT_LINE_US) {
                for (r in estimateSpans(plain, playheadUs, estEnd, matcher)) {
                    schedule.add(r.first, r.last + 1L)
                }
                return false
            }
            return true
        }
    }

    /** Drops heard words & bursts older than [cutUs] (safe to call even when profanity muting is off). */
    fun pruneHeardBefore(cutUs: Long) {
        if (cutUs <= 0L) return
        synchronized(lock) {
            if (heard.isNotEmpty() && heard.first().startUs < cutUs) {
                val keepFrom = heard.indexOfFirst { it.startUs >= cutUs }
                if (keepFrom < 0) {
                    heard.clear()
                    heardByStart.clear()
                } else if (keepFrom > 0) {
                    for (k in 0 until keepFrom) heardByStart.remove(heard[k].startUs)
                    heard.subList(0, keepFrom).clear()
                }
            }
            if (bursts.isNotEmpty() && bursts.first().first < cutUs) {
                val keepFrom = bursts.indexOfFirst { it.first >= cutUs }
                if (keepFrom < 0) bursts.clear() else if (keepFrom > 0) bursts.subList(0, keepFrom).clear()
            }
        }
    }

    fun heardBetween(fromUs: Long, toUs: Long): List<HeardWord> = synchronized(lock) {
        if (heard.isEmpty()) return@synchronized emptyList()
        val rawIdx = heard.binarySearch { it.startUs.compareTo(fromUs) }
        val startIdx = if (rawIdx >= 0) rawIdx else -rawIdx - 1
        if (startIdx >= heard.size) return@synchronized emptyList()
        val out = ArrayList<HeardWord>()
        for (i in startIdx until heard.size) {
            val w = heard[i]
            if (w.startUs > toUs) break
            out.add(w)
        }
        out
    }

    fun allHeardSnapshot(): List<Pair<Long, String>> = synchronized(lock) {
        heard.map { (it.startUs / 1_000L) to it.text }
    }

    fun stats(): String = synchronized(lock) {
        "located=$located fallback=$fallbacks heardUntil=${if (lastHeardEndUs == Long.MIN_VALUE) "-" else clock(lastHeardEndUs)} " +
            "heardSwears=$heardSwears flagged=${flagged.size} heard=${heard.size} mutes=${schedule.size}"
    }

    fun reset() {
        synchronized(lock) {
            heard.clear()
            heardByStart.clear()
            bursts.clear()
            schedule.clear()
            rawCues = null
            subtitleDelayUs = 0L
            flagged = emptyList()
            resolved = BooleanArray(0)
            guessed = BooleanArray(0)
            lastPlayheadUs = Long.MIN_VALUE
            cuesKnownFlag = false
            located = 0
            fallbacks = 0
            heardSwears = 0
            lastHeardEndUs = Long.MIN_VALUE
        }
    }

    private fun insertHeardLocked(w: HeardWord) {
        val existing = heardByStart[w.startUs]
        if (existing != null) {
            heardByStart[w.startUs] = w
            val idx = heard.binarySearch { it.startUs.compareTo(w.startUs) }
            if (idx >= 0) heard[idx] = w
            return
        }
        val insertAt = heard.binarySearch { it.startUs.compareTo(w.startUs) }
        val pos = if (insertAt >= 0) insertAt else -insertAt - 1
        // Deduplicate identical words re-heard across overlapping 2 s rolling windows (shifted by a few frames).
        if (pos > 0) {
            val prev = heard[pos - 1]
            if (abs(w.startUs - prev.startUs) <= OVERLAP_DEDUP_US && prev.text.equals(w.text, ignoreCase = true)) {
                return
            }
        }
        if (pos < heard.size) {
            val next = heard[pos]
            if (abs(next.startUs - w.startUs) <= OVERLAP_DEDUP_US && next.text.equals(w.text, ignoreCase = true)) {
                return
            }
        }
        heardByStart[w.startUs] = w
        heard.add(pos, w)
    }

    private fun resolveLocked(i: Int, force: Boolean) {
        val c = flagged[i]
        if (listening) {
            val spans = WordLocator.locate(c.text, c.startUs, c.endUs, heard, matcher)
            if (!spans.isNullOrEmpty()) {
                val padded = spans.map { (s, e) ->
                    val w = heardByStart[s]
                    (s - leadPad(w)) until (e + tailPad(w))
                }
                schedule.set(lineKey(i), padded)
                resolved[i] = true
                guessed[i] = false
                located++
                log("placed ${padded.size} swear(s) in line ${clock(c.startUs)}")
                return
            }
        }
        if (!force) return

        var spans: List<LongRange>? = if (listening) burstSpansLocked(c) else null
        val heardOther = listening && heard.any { it.startUs in (c.startUs - 300_000L)..(c.endUs + 300_000L) }
        if (spans == null && heardOther && noisySafe) {
            spans = noisyLineSpans(c)
        }
        if (spans == null) {
            spans = if (c.markerSpans.isNotEmpty()) {
                if (listening) narrowMarkerSpans(c.markerSpans) else c.markerSpans
            } else {
                estimateSpans(
                    text = c.text,
                    startUs = c.startUs,
                    endUs = c.endUs,
                    matcher = matcher,
                    tight = listening && !noisySafe,
                )
            }
        }
        schedule.set(lineKey(i), spans)
        if (listening) guessed[i] = true else resolved[i] = true
        fallbacks++
    }

    private fun burstSpansLocked(c: CleanCue): List<LongRange>? {
        val inRange = bursts.filter { it.first in (c.startUs - 300_000L)..(c.endUs + 300_000L) }
        if (inRange.isEmpty()) return null
        val plain = CleanCue.stripTags(c.text).replace(ProfanityMatcher.MUTE_MARK.toString(), "")
        val tokens = WordLocator.tokenize(plain, matcher)
        if (tokens.isEmpty()) return null
        val out = ArrayList<LongRange>()
        if (inRange.size == tokens.size) {
            for (k in tokens.indices) {
                if (tokens[k].swear) {
                    out.add((inRange[k].first - EXACT_PAD_US) until (inRange[k].second + EXACT_PAD_US))
                }
            }
            return out.ifEmpty { null }
        }
        if (noisySafe) return null
        var speech = 0L
        for (b in inRange) speech += b.second - b.first
        var letters = 0
        for (t in tokens) letters += max(1, t.norm.length)
        var before = 0
        for (t in tokens) {
            val len = max(1, t.norm.length)
            if (t.swear) {
                val from = speechTimeAt(inRange, speech * before / letters)
                val to = speechTimeAt(inRange, speech * (before + len) / letters)
                val mid = (from + to) / 2
                val half = max(BURST_GUESS_HALF_US, (to - from) / 2 + 60_000L)
                out.add((mid - half) until (mid + half))
            }
            before += len
        }
        return out.ifEmpty { null }
    }

    private fun noisyLineSpans(c: CleanCue): List<LongRange> {
        if (c.endUs - c.startUs <= NOISY_WHOLE_LINE_US) {
            return listOf((c.startUs - LINE_PAD_US) until (c.endUs + LINE_PAD_US))
        }
        val plain = CleanCue.stripTags(c.text).replace(ProfanityMatcher.MUTE_MARK.toString(), "")
        val dur = c.endUs - c.startUs
        val out = ArrayList<LongRange>()
        for (h in matcher.find(plain)) {
            val center = c.startUs + dur * (h.first + h.last + 1) / 2 / max(1, plain.length)
            out.add(max(c.startUs - LINE_PAD_US, center - NOISY_HALF_US) until min(c.endUs + LINE_PAD_US, center + NOISY_HALF_US))
        }
        return out.ifEmpty { listOf((c.startUs - LINE_PAD_US) until (c.endUs + LINE_PAD_US)) }
    }

    private fun lineKey(i: Int): String = "line:${flagged[i].startUs}:$i"

    private fun clearLineMutesLocked() {
        for (i in flagged.indices) schedule.remove(lineKey(i))
    }

    private fun leadPad(w: HeardWord?): Long = if (w != null && w.exactEdges) EXACT_PAD_US else padUs

    private fun tailPad(w: HeardWord?): Long = if (w != null && w.exactEdges) EXACT_PAD_US else TAIL_PAD_US

    companion object {
        const val TAIL_PAD_US = 30_000L
        const val EXACT_PAD_US = 25_000L
        const val DECISION_LEAD_US = 450_000L
        const val LINE_PAD_US = 100_000L
        const val SHORT_LINE_US = 2_200_000L
        const val TIGHT_SHORT_LINE_US = 900_000L
        const val MIN_GUESS_HALF_US = 550_000L
        const val TIGHT_GUESS_HALF_US = 320_000L
        const val KEEP_HEARD_US = 60_000_000L
        const val BURST_GUESS_HALF_US = 280_000L
        const val NOISY_WHOLE_LINE_US = 2_600_000L
        const val NOISY_HALF_US = 650_000L
        const val MARKER_HALF_US = 300_000L
        const val OVERLAP_DEDUP_US = 180_000L

        internal fun clock(us: Long): String {
            val s = max(0L, us / 1_000_000L)
            val h = s / 3600
            val m = (s / 60) % 60
            val sec = s % 60
            val tenths = max(0L, us / 100_000L) % 10
            return "$h:${m.toString().padStart(2, '0')}:${sec.toString().padStart(2, '0')}.$tenths"
        }

        private fun speechTimeAt(bursts: List<Pair<Long, Long>>, offsetUs: Long): Long {
            var left = offsetUs
            for (b in bursts) {
                val d = b.second - b.first
                if (left <= d) return b.first + left
                left -= d
            }
            return bursts.last().second
        }

        internal fun narrowMarkerSpans(spans: List<LongRange>): List<LongRange> = spans.map { s ->
            val endExcl = s.last + 1L
            val mid = (s.first + endExcl) / 2
            val half = min((endExcl - s.first) / 2, MARKER_HALF_US)
            (mid - half) until (mid + half)
        }

        internal fun estimateSpans(
            text: String,
            startUs: Long,
            endUs: Long,
            matcher: ProfanityMatcher,
            tight: Boolean = false,
        ): List<LongRange> {
            val plain = CleanCue.stripTags(text).replace(ProfanityMatcher.MUTE_MARK.toString(), "")
            val hits = matcher.find(plain)
            val dur = endUs - startUs
            val shortLimit = if (tight) TIGHT_SHORT_LINE_US else SHORT_LINE_US
            if (hits.isEmpty() || dur <= shortLimit || plain.isEmpty()) {
                return listOf((startUs - LINE_PAD_US) until (endUs + LINE_PAD_US))
            }
            val minHalf = if (tight) TIGHT_GUESS_HALF_US else MIN_GUESS_HALF_US
            val pct = if (tight) 8 else 12
            val half = max(minHalf, dur * pct / 100)
            return hits.map { h ->
                val center = startUs + dur * (h.first + h.last + 1) / 2 / plain.length
                max(startUs - LINE_PAD_US, center - half) until min(endUs + LINE_PAD_US, center + half)
            }
        }
    }
}
