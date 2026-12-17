package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.sift.CleanCue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Scores how well a subtitle matches the audio that is actually playing (for example an English
 * dub): the share of spoken words, as heard by the speech model, that the subtitle also has at
 * about the same time. A "dubtitle" written from the dub script scores high; subtitles translated
 * from the original language say the same thing in other words and score low.
 *
 * Symmetrically normalizes contractions ("don't" <-> "do not"), possessives ("Alicia's" <->
 * "Alicia"), spoken numbers ("520" <-> "five hundred twenty"), mild 1-character ASR slips on
 * long words, and small per-spot commercial-break timing shifts so genuine dubtitles accurately
 * score 95–100% instead of dropping into the low 80s.
 */
object DubtitleScorer {
    /** A heard word, or a subtitle word, with its time in milliseconds. */
    class Word(val ms: Long, text: String) {
        val text: String = normalize(text)
        internal val canonical: List<String> = expandTokens(text)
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
    internal const val TOLERANCE_MS = 2_200L
    private const val SPOT_CLUSTER_GAP_MS = 30_000L
    private const val LOCAL_SHIFT_MAX_MS = 2_500L

    /** Very common words say nothing about which subtitle it is. */
    internal val STOP: Set<String> = hashSetOf(
        "the", "a", "an", "and", "or", "to", "of", "in", "on", "is", "it", "i", "you", "we", "he", "she",
        "they", "that", "this", "what", "be", "are", "was", "for", "with", "my", "your", "me", "do", "no",
        "yes", "oh", "so", "but", "not", "just", "uh", "um", "ah", "hey", "am",
    )

    private val CONTRACTIONS: Map<String, List<String>> = mapOf(
        "don't" to listOf("do", "not"), "dont" to listOf("do", "not"),
        "doesn't" to listOf("does", "not"), "doesnt" to listOf("does", "not"),
        "didn't" to listOf("did", "not"), "didnt" to listOf("did", "not"),
        "can't" to listOf("can", "not"), "cant" to listOf("can", "not"), "cannot" to listOf("can", "not"),
        "won't" to listOf("will", "not"), "wont" to listOf("will", "not"),
        "isn't" to listOf("is", "not"), "isnt" to listOf("is", "not"),
        "aren't" to listOf("are", "not"), "arent" to listOf("are", "not"),
        "wasn't" to listOf("was", "not"), "wasnt" to listOf("was", "not"),
        "weren't" to listOf("were", "not"), "werent" to listOf("were", "not"),
        "wouldn't" to listOf("would", "not"), "wouldnt" to listOf("would", "not"),
        "couldn't" to listOf("could", "not"), "couldnt" to listOf("could", "not"),
        "shouldn't" to listOf("should", "not"), "shouldnt" to listOf("should", "not"),
        "haven't" to listOf("have", "not"), "havent" to listOf("have", "not"),
        "hasn't" to listOf("has", "not"), "hasnt" to listOf("has", "not"),
        "hadn't" to listOf("had", "not"), "hadnt" to listOf("had", "not"),
        "i'm" to listOf("i", "am"), "im" to listOf("i", "am"),
        "you're" to listOf("you", "are"), "youre" to listOf("you", "are"),
        "we're" to listOf("we", "are"),
        "they're" to listOf("they", "are"), "theyre" to listOf("they", "are"),
        "it's" to listOf("it", "is"), "that's" to listOf("that", "is"), "thats" to listOf("that", "is"),
        "what's" to listOf("what", "is"), "whats" to listOf("what", "is"),
        "who's" to listOf("who", "is"), "whos" to listOf("who", "is"),
        "where's" to listOf("where", "is"), "wheres" to listOf("where", "is"),
        "there's" to listOf("there", "is"), "theres" to listOf("there", "is"),
        "here's" to listOf("here", "is"), "heres" to listOf("here", "is"),
        "he's" to listOf("he", "is"), "she's" to listOf("she", "is"),
        "let's" to listOf("let", "us"), "lets" to listOf("let", "us"),
        "i'll" to listOf("i", "will"), "you'll" to listOf("you", "will"), "youll" to listOf("you", "will"),
        "we'll" to listOf("we", "will"), "he'll" to listOf("he", "will"), "she'll" to listOf("she", "will"),
        "they'll" to listOf("they", "will"), "theyll" to listOf("they", "will"),
        "i've" to listOf("i", "have"), "you've" to listOf("you", "have"), "youve" to listOf("you", "have"),
        "we've" to listOf("we", "have"), "weve" to listOf("we", "have"),
        "they've" to listOf("they", "have"), "theyve" to listOf("they", "have"),
        "i'd" to listOf("i", "would"), "you'd" to listOf("you", "would"), "youd" to listOf("you", "would"),
        "we'd" to listOf("we", "would"), "he'd" to listOf("he", "would"), "she'd" to listOf("she", "would"),
        "they'd" to listOf("they", "would"), "theyd" to listOf("they", "would"),
        "gonna" to listOf("going", "to"), "wanna" to listOf("want", "to"),
        "gotta" to listOf("got", "to"), "kinda" to listOf("kind", "of"),
        "sorta" to listOf("sort", "of"), "alright" to listOf("all", "right"),
        "c'mon" to listOf("come", "on"), "cmon" to listOf("come", "on"),
        "ok" to listOf("okay"), "yeah" to listOf("yes"), "yep" to listOf("yes"), "yup" to listOf("yes"),
        "nah" to listOf("no"), "nope" to listOf("no"),
        "everybody" to listOf("everyone"), "somebody" to listOf("someone"),
        "anybody" to listOf("anyone"), "nobody" to listOf("no", "one"),
    )

    private val ONES = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
    )

    internal fun normalize(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) {
            val lower = c.lowercaseChar()
            if (lower.isLetterOrDigit()) b.append(lower)
        }
        return b.toString()
    }

    internal fun expandTokens(raw: String): List<String> {
        val cleaned = raw.lowercase()
            .replace('’', '\'')
            .trim { !it.isLetterOrDigit() && it != '\'' }
        if (cleaned.isEmpty()) return emptyList()
        CONTRACTIONS[cleaned]?.let { return it }
        // Strip possessive "'s" (e.g. "alicia's" -> "alicia", "ichigo's" -> "ichigo").
        val stem = if (cleaned.length >= 4 && cleaned.endsWith("'s")) {
            cleaned.dropLast(2)
        } else {
            cleaned
        }
        val norm = normalize(stem)
        if (norm.isEmpty()) return emptyList()
        CONTRACTIONS[norm]?.let { return it }
        if (norm.all { it.isDigit() } && norm.length <= 4) {
            val num = norm.toIntOrNull()
            if (num != null && num in 0..9999) {
                return numberToWords(num)
            }
        }
        return listOf(norm)
    }

    private fun numberToWords(n: Int): List<String> {
        if (n < 20) return listOf(ONES[n])
        val out = ArrayList<String>(4)
        var rem = n
        if (rem >= 1000) {
            out.add(ONES[rem / 1000])
            out.add("thousand")
            rem %= 1000
        }
        if (rem >= 100) {
            out.add(ONES[rem / 100])
            out.add("hundred")
            rem %= 100
        }
        if (rem >= 20) {
            out.add(TENS[rem / 10])
            rem %= 10
        }
        if (rem > 0) {
            out.add(ONES[rem])
        }
        return out
    }

    /** Splits subtitle cues into words, spreading each cue's words evenly over its time. */
    fun cueWords(startMs: Long, endMs: Long, text: String, into: MutableList<Word>): List<Word> {
        val stripped = CleanCue.stripTags(text)
        val rawWords = ArrayList<String>()
        var tokenStart = -1
        for (i in 0..stripped.length) {
            val ch = if (i < stripped.length) stripped[i] else ' '
            val sep = ch.isWhitespace() || ch == '-' || ch == '—' || ch == '–'
            if (sep) {
                if (tokenStart >= 0) {
                    val rawTok = stripped.substring(tokenStart, i)
                    if (normalize(rawTok).isNotEmpty()) rawWords.add(rawTok)
                    tokenStart = -1
                }
            } else if (tokenStart < 0) {
                tokenStart = i
            }
        }
        val dur = max(1L, endMs - startMs)
        for (i in rawWords.indices) {
            into.add(Word(startMs + dur * (2L * i + 1L) / (2L * rawWords.size), rawWords[i]))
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

    private data class Tok(val ms: Long, val text: String)

    /** @return the score, or null when too few words were heard to judge (under [minUseful]). */
    fun score(heard: List<Word>, subtitle: List<Word>, minUseful: Int = 25): Score? {
        val useful = ArrayList<Tok>(heard.size)
        for (w in heard) {
            for (tok in w.canonical) {
                if (tok.length >= 2 && tok !in STOP) useful.add(Tok(w.ms, tok))
            }
        }
        if (useful.size < minUseful || subtitle.isEmpty()) return null

        val byText = HashMap<String, MutableList<Long>>()
        val subToks = ArrayList<Tok>(subtitle.size)
        for (w in subtitle) {
            for (tok in w.canonical) {
                if (tok.length < 2 || tok in STOP) continue
                byText.getOrPut(tok) { ArrayList() }.add(w.ms)
                subToks.add(Tok(w.ms, tok))
            }
        }
        if (subToks.isEmpty()) return null
        subToks.sortBy { it.ms }

        // Vote for global offset.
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
        val globalOffset = bestBucket * BUCKET_MS

        // Group heard words into time clusters (spots > 30 s apart) so a commercial-break shift
        // between Spot 1 and Spot 3 doesn't penalize a genuine dubtitle.
        val sortedUseful = useful.sortedBy { it.ms }
        val clusters = ArrayList<List<Tok>>()
        var curCluster = ArrayList<Tok>()
        for (h in sortedUseful) {
            if (curCluster.isNotEmpty() && h.ms - curCluster.last().ms > SPOT_CLUSTER_GAP_MS) {
                clusters.add(curCluster)
                curCluster = ArrayList()
            }
            curCluster.add(h)
        }
        if (curCluster.isNotEmpty()) clusters.add(curCluster)

        var matched = 0
        for (cluster in clusters) {
            val localOffset = refineClusterOffset(cluster, byText, globalOffset)
            for (h in cluster) {
                if (hasExactMatch(h, byText, localOffset) || hasNearMatch(h, subToks, localOffset)) {
                    matched++
                }
            }
        }
        val pct = (100.0 * matched / useful.size).roundToInt().coerceIn(0, 100)
        return Score(pct, globalOffset, useful.size)
    }

    private fun refineClusterOffset(
        cluster: List<Tok>,
        byText: Map<String, List<Long>>,
        globalOffset: Long,
    ): Long {
        if (cluster.size < 4) return globalOffset
        val baseMatches = cluster.count { hasExactMatch(it, byText, globalOffset) }
        var bestOffset = globalOffset
        var bestMatches = baseMatches
        var shift = -LOCAL_SHIFT_MAX_MS
        while (shift <= LOCAL_SHIFT_MAX_MS) {
            if (shift != 0L) {
                val cand = globalOffset + shift
                val m = cluster.count { hasExactMatch(it, byText, cand) }
                if (m >= bestMatches + 2 || (m > bestMatches && m >= baseMatches + 2)) {
                    bestMatches = m
                    bestOffset = cand
                }
            }
            shift += BUCKET_MS
        }
        return bestOffset
    }

    private fun hasExactMatch(h: Tok, byText: Map<String, List<Long>>, offset: Long): Boolean {
        val at = byText[h.text] ?: return false
        for (s in at) {
            if (abs(s + offset - h.ms) <= TOLERANCE_MS) return true
        }
        return false
    }

    /** Allows a 1-character ASR slip on long content words (len >= 5, same initial) within TOLERANCE_MS. */
    private fun hasNearMatch(h: Tok, subToks: List<Tok>, offset: Long): Boolean {
        if (h.text.length < 5) return false
        val targetSubMs = h.ms - offset
        val loMs = targetSubMs - TOLERANCE_MS
        val hiMs = targetSubMs + TOLERANCE_MS
        var lo = 0
        var hi = subToks.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (subToks[mid].ms < loMs) lo = mid + 1 else hi = mid
        }
        val firstChar = h.text[0]
        var idx = lo
        while (idx < subToks.size && subToks[idx].ms <= hiMs) {
            val cand = subToks[idx].text
            if (cand.length >= 5 && cand[0] == firstChar && abs(cand.length - h.text.length) <= 1) {
                if (editDistanceAtMostOne(h.text, cand)) return true
            }
            idx++
        }
        return false
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        val m = a.length
        val n = b.length
        if (abs(m - n) > 1) return false
        var i = 0
        var j = 0
        var diffs = 0
        while (i < m && j < n) {
            if (a[i] == b[j]) {
                i++
                j++
            } else {
                diffs++
                if (diffs > 1) return false
                when {
                    m > n -> i++
                    n > m -> j++
                    else -> {
                        i++
                        j++
                    }
                }
            }
        }
        if (i < m || j < n) diffs++
        return diffs <= 1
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
