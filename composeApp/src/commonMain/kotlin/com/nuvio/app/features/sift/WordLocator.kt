package com.nuvio.app.features.sift

import kotlin.math.abs
import kotlin.math.min

/**
 * Finds when each swear in a subtitle line is actually spoken by semi-global alignment of
 * subtitle words against the words the recogniser heard around the line's time.
 */
object WordLocator {
    private const val WINDOW_SLACK_US = 1_000_000L
    private const val MAX_GUESS_US = 650_000L

    data class Token(
        val norm: String,
        val swear: Boolean,
    )

    internal fun tokenize(text: String, matcher: ProfanityMatcher): List<Token> {
        val hits = matcher.find(text)
        val out = ArrayList<Token>()
        var i = 0
        val len = text.length
        while (i < len) {
            val ch = text[i]
            val start = i
            when {
                ch.isLetter() -> {
                    i++
                    while (i < len && isWordBody(text[i])) i++
                }
                ch == '*' -> {
                    while (i < len && text[i] == '*') i++
                    if (i - start < 2) continue
                }
                ch.isDigit() -> {
                    while (i < len && text[i].isDigit()) i++
                }
                else -> {
                    i++
                    continue
                }
            }
            val end = i
            val isSwear = hits.any { start <= it.last && end > it.first }
            out.add(Token(normalize(text.substring(start, end)), isSwear))
        }
        return out
    }

    private fun isWordBody(c: Char): Boolean =
        c.isLetterOrDigit() || c == '\'' || c == '*' || c == '#' || c == '@' || c == '$' || c == '%' || c == '!'

    fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            if (c.isLetterOrDigit()) sb.append(c.lowercaseChar())
        }
        return sb.toString()
    }

    fun similar(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val la = a.length
        val lb = b.length
        if (min(la, lb) >= 3 && abs(la - lb) <= 2 && (a.startsWith(b) || b.startsWith(a))) return true
        return min(la, lb) >= 4 && abs(la - lb) <= 1 && editDistance(a, b) <= 1
    }

    fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }

    /**
     * @param cueEndUs end of the line, or [Long.MIN_VALUE] when unknown (a line just shown on screen)
     * @return list of `(startUs, endUs)` media ranges of each swear without padding, or null when
     *     the line could not be placed in what was heard.
     */
    fun locate(
        cueText: String,
        cueStartUs: Long,
        cueEndUs: Long,
        heardAll: List<HeardWord>,
        matcher: ProfanityMatcher,
    ): List<Pair<Long, Long>>? {
        val cue = tokenize(cueText, matcher)
        if (cue.none { it.swear }) return emptyList()

        val end = if (cueEndUs == Long.MIN_VALUE) cueStartUs + 7_000_000L else cueEndUs
        val heard = heardAll.filter { it.startUs >= cueStartUs - WINDOW_SLACK_US && it.startUs <= end + WINDOW_SLACK_US }
        if (heard.isEmpty()) return null

        val n = cue.size
        val m = heard.size
        val hn = Array(m) { normalize(heard[it].text) }
        val hSwear = BooleanArray(m) { matcher.isSwearWord(heard[it].text) }

        val score = Array(n + 1) { DoubleArray(m + 1) }
        val move = Array(n + 1) { ByteArray(m + 1) } // 1 diag, 2 up (cue gap), 3 left (heard skip)
        for (i in 1..n) {
            score[i][0] = score[i - 1][0] - 1.0
            move[i][0] = 2
        }
        for (i in 1..n) {
            val t = cue[i - 1]
            for (j in 1..m) {
                val pair = when {
                    t.swear && hSwear[j - 1] -> 3.0
                    !t.swear && similar(t.norm, hn[j - 1]) -> 2.0
                    else -> -0.6
                }
                val diag = score[i - 1][j - 1] + pair
                val up = score[i - 1][j] - 1.0
                val left = score[i][j - 1] - 0.4
                when {
                    diag >= up && diag >= left -> {
                        score[i][j] = diag
                        move[i][j] = 1
                    }
                    up >= left -> {
                        score[i][j] = up
                        move[i][j] = 2
                    }
                    else -> {
                        score[i][j] = left
                        move[i][j] = 3
                    }
                }
            }
        }

        var bestJ = 0
        for (j in 1..m) {
            if (score[n][j] > score[n][bestJ]) bestJ = j
        }

        val alignedTo = IntArray(n) { -1 }
        val anchor = BooleanArray(n)
        var i = n
        var j = bestJ
        while (i > 0) {
            val mv = if (j == 0) 2 else move[i][j].toInt()
            when (mv) {
                1 -> {
                    alignedTo[i - 1] = j - 1
                    val t = cue[i - 1]
                    anchor[i - 1] = if (t.swear) hSwear[j - 1] else similar(t.norm, hn[j - 1])
                    i--
                    j--
                }
                2 -> i--
                else -> j--
            }
        }

        var anchors = 0
        var plainTokens = 0
        for (k in 0 until n) {
            if (!cue[k].swear) {
                plainTokens++
                if (anchor[k]) anchors++
            }
        }

        val out = ArrayList<Pair<Long, Long>>()
        for (k in 0 until n) {
            if (!cue[k].swear) continue
            val a = alignedTo[k]
            if (a >= 0 && hSwear[a]) {
                out.add(heard[a].startUs to heard[a].endUs)
                continue
            }
            var prev = -1
            var next = -1
            for (p in (k - 1) downTo 0) {
                if (!cue[p].swear && anchor[p]) {
                    prev = alignedTo[p]
                    break
                }
            }
            for (q in (k + 1) until n) {
                if (!cue[q].swear && anchor[q]) {
                    next = alignedTo[q]
                    break
                }
            }
            val trusted = anchors >= min(2, plainTokens) && anchors > 0
            if (!trusted || (prev < 0 && next < 0)) return null

            when {
                a >= 0 && (prev < 0 || a > prev) && (next < 0 || a < next) -> {
                    out.add(heard[a].startUs to heard[a].endUs)
                }
                prev >= 0 && next >= 0 -> {
                    if (next - prev > 1) {
                        out.add(heard[prev + 1].startUs to heard[next - 1].endUs)
                    } else {
                        var s = heard[prev].endUs
                        var e = heard[next].startUs
                        if (e - s < 150_000L) {
                            s = (s + e) / 2 - 200_000L
                            e = s + 400_000L
                        }
                        out.add(s to min(e, s + 2 * MAX_GUESS_US))
                    }
                }
                prev >= 0 -> {
                    val s = heard[prev].endUs
                    out.add(s to s + MAX_GUESS_US)
                }
                else -> {
                    val e = heard[next].startUs
                    out.add((e - MAX_GUESS_US) to e)
                }
            }
        }
        return out
    }
}
