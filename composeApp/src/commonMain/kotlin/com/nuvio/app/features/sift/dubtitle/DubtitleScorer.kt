package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.sift.CleanCue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Scores how well a subtitle matches the audio that is actually playing (for example an English
 * dub): the share of spoken words, as heard by the speech model, that the subtitle also has at
 * about the same time. A "dubtitle" written from the dub script scores high; subtitles translated
 * from the original language say the same thing in other words and score low.
 *
 * The subtitle may be offset from the audio, so the best offset is found first (every heard word
 * votes for the offsets at which the subtitle has the same word), and returned too, for syncing.
 */
object DubtitleScorer {
    /** A heard word, or a subtitle word, with its time in milliseconds. */
    class Word(val ms: Long, text: String) {
        val text: String = normalize(text)
    }

    data class Score(
        /** 0-100: share of heard words the subtitle has at the found offset. */
        val percent: Int,
        /** Add this to the subtitle's times to line them up with the audio. */
        val offsetMs: Long,
        val heardWords: Int,
    ) {
        override fun toString(): String = "$percent% at $offsetMs ms ($heardWords words)"
    }

    internal const val MAX_OFFSET_MS = 60_000L
    internal const val BUCKET_MS = 250L
    internal const val TOLERANCE_MS = 1_500L

    /** Very common words say nothing about which subtitle it is. */
    internal val STOP: Set<String> = hashSetOf(
        "the", "a", "an", "and", "or", "to", "of", "in", "on", "is", "it", "i", "you", "we", "he", "she",
        "they", "that", "this", "what", "be", "are", "was", "for", "with", "my", "your", "me", "do", "no",
        "yes", "oh", "so", "but", "not", "just", "uh", "um", "ah", "hey",
    )

    internal fun normalize(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) {
            val lower = c.lowercaseChar()
            if (lower.isLetterOrDigit()) b.append(lower)
        }
        return b.toString()
    }

    /** Splits subtitle cues into words, spreading each cue's words evenly over its time. */
    fun cueWords(startMs: Long, endMs: Long, text: String, into: MutableList<Word>): List<Word> {
        val stripped = CleanCue.stripTags(text)
        val words = ArrayList<String>()
        var tokenStart = -1
        for (i in 0..stripped.length) {
            val ch = if (i < stripped.length) stripped[i] else ' '
            val sep = ch.isWhitespace() || ch == '-' || ch == '—' || ch == '–'
            if (sep) {
                if (tokenStart >= 0) {
                    val n = normalize(stripped.substring(tokenStart, i))
                    if (n.isNotEmpty()) words.add(n)
                    tokenStart = -1
                }
            } else if (tokenStart < 0) {
                tokenStart = i
            }
        }
        val dur = max(1L, endMs - startMs)
        for (i in words.indices) {
            into.add(Word(startMs + dur * (2L * i + 1L) / (2L * words.size), words[i]))
        }
        return into
    }

    /** Extracts all words from parsed [CleanCue] cues. */
    fun cuesToWords(cues: List<CleanCue>): List<Word> {
        val into = ArrayList<Word>(cues.size * 6)
        for (c in cues) {
            cueWords(c.startUs / 1_000L, c.endUs / 1_000L, c.text, into)
        }
        return into
    }

    /** @return the score, or null when too few words were heard to judge (under [minUseful]). */
    fun score(heard: List<Word>, subtitle: List<Word>, minUseful: Int = 25): Score? {
        val useful = ArrayList<Word>()
        for (w in heard) {
            if (w.text.length >= 2 && w.text !in STOP) useful.add(w)
        }
        if (useful.size < minUseful || subtitle.isEmpty()) return null

        val byText = HashMap<String, MutableList<Long>>()
        for (w in subtitle) {
            if (w.text.length < 2 || w.text in STOP) continue
            byText.getOrPut(w.text) { ArrayList() }.add(w.ms)
        }

        // Vote for offsets.
        val votes = HashMap<Long, Int>()
        for (h in useful) {
            val at = byText[h.text] ?: continue
            for (s in at) {
                val off = h.ms - s
                if (abs(off) > MAX_OFFSET_MS) continue
                val b = (off.toDouble() / BUCKET_MS).roundToLong()
                votes[b] = (votes[b] ?: 0) + 1
                votes[b - 1] = (votes[b - 1] ?: 0) + 1
                votes[b + 1] = (votes[b + 1] ?: 0) + 1
            }
        }
        var bestBucket = 0L
        var best = -1
        for ((bucket, count) in votes) {
            if (count > best || (count == best && abs(bucket) < abs(bestBucket))) {
                best = count
                bestBucket = bucket
            }
        }
        val offset = bestBucket * BUCKET_MS

        // Share of heard words the subtitle has near the same time.
        var matched = 0
        for (h in useful) {
            val at = byText[h.text] ?: continue
            for (s in at) {
                if (abs(s + offset - h.ms) <= TOLERANCE_MS) {
                    matched++
                    break
                }
            }
        }
        return Score((100.0 * matched / useful.size).roundToInt(), offset, useful.size)
    }

    /**
     * Hints from file names: subtitles named as dub subtitles, or matching the stream's dub tags,
     * get a small boost; "forced" and "signs" get a penalty.
     */
    fun nameBonus(subtitleName: String?, streamName: String?): Int {
        val s = subtitleName?.lowercase().orEmpty()
        val v = streamName?.lowercase().orEmpty()
        var bonus = 0
        if (s.contains("dubtitle") || s.contains("dub")) bonus += 5
        if ((v.contains("dub") || v.contains("dual audio")) && s.contains("dub")) bonus += 3
        if (s.contains("forced") || s.contains("signs")) bonus -= 10
        return bonus
    }
}
