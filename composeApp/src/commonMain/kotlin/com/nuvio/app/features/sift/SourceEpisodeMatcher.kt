package com.nuvio.app.features.sift

/**
 * Nuvio Sift: reads a source's name, title, description and file name and decides whether it is
 * the episode being opened. Used so the dub-first ordering for anime never floats the wrong show
 * (Naruto Shippuden for Naruto) or the wrong episode to the top.
 *
 * Uses pure linear scans (no recursive regex / lookarounds) so it is safe on iOS Kotlin/Native.
 */
object SourceEpisodeMatcher {
    const val MISMATCH = -1
    const val UNKNOWN = 0
    const val MATCH = 1

    /** Words that mark a different show or sequel when the wanted title doesn't have them. */
    private val SEQUEL_MARKERS = arrayOf(
        "shippuden", "shippuuden", "boruto", "next generations", "brotherhood", "kai",
        "zoku", "2nd season", "3rd season", "season 2", "season 3", "final season",
        "the movie", "movie", "ova", "oad", "special", "recap",
    )

    /**
     * @param text everything known about the source (name, title, description, file name)
     * @param showTitle the show's name, e.g. "Naruto"
     * @param season the wanted season, or null when unknown (anime ids often have none)
     * @param episode the wanted episode number, or null for a film
     * @return [MATCH], [MISMATCH] or [UNKNOWN]
     */
    fun match(text: String?, showTitle: String?, season: Int?, episode: Int?): Int {
        if (text.isNullOrEmpty()) return UNKNOWN
        val t = text.lowercase().replace('_', ' ').replace('.', ' ')
        val title = showTitle?.lowercase().orEmpty()

        // Another show in the same franchise: "Naruto Shippuden" when "Naruto" is wanted.
        if (title.isNotEmpty()) {
            for (marker in SEQUEL_MARKERS) {
                if (!title.contains(marker) && containsWord(t, marker)) return MISMATCH
            }
        }
        if (episode == null) return UNKNOWN

        var sawEpisode = false
        val len = t.length

        // 1. Scan SxxEyy and NxNN
        var i = 0
        while (i < len) {
            if (t[i] == 's' && isWordStart(t, i)) {
                val parsed = parseSxxEyy(t, i)
                if (parsed != null) {
                    sawEpisode = true
                    if (parsed.second == episode && (season == null || parsed.first == season)) return MATCH
                }
            } else if (t[i].isDigit() && isWordStart(t, i)) {
                val parsed = parseNxNN(t, i)
                if (parsed != null) {
                    sawEpisode = true
                    if (parsed.second == episode && (season == null || parsed.first == season)) return MATCH
                }
            }
            i++
        }

        // 2. Scan ranges ("001-220", "1~26", "1 to 26")
        var inBatch = false
        var sawBatch = false
        i = 0
        while (i < len) {
            if (t[i].isDigit() && isWordStart(t, i)) {
                val aStart = i
                var aEnd = i
                while (aEnd < len && t[aEnd].isDigit() && aEnd - aStart < 4) aEnd++
                val a = t.substring(aStart, aEnd).toIntOrNull()
                if (a != null && (aEnd == len || !t[aEnd].isDigit())) {
                    var p = aEnd
                    while (p < len && t[p] == ' ') p++
                    val sepLen = when {
                        p < len && (t[p] == '-' || t[p] == '~') -> 1
                        p + 1 < len && t[p] == 't' && t[p + 1] == 'o' && (p + 2 >= len || !t[p + 2].isLetterOrDigit()) -> 2
                        else -> 0
                    }
                    if (sepLen > 0) {
                        p += sepLen
                        while (p < len && t[p] == ' ') p++
                        val bStart = p
                        var bEnd = p
                        while (bEnd < len && t[bEnd].isDigit() && bEnd - bStart < 4) bEnd++
                        if (bEnd > bStart && (bEnd == len || !t[bEnd].isLetterOrDigit())) {
                            val b = t.substring(bStart, bEnd).toIntOrNull()
                            if (b != null && b > a && a <= 2000 && !looksLikeResolutionOrYear(a) && !looksLikeResolutionOrYear(b)) {
                                sawBatch = true
                                if (episode in a..b) inBatch = true
                            }
                        }
                    }
                }
                i = aEnd
            } else {
                i++
            }
        }

        // 3. Scan explicit episode indicators: "ep 12", "episode 12", "e12", "- 12", "#12"
        val numbers = ArrayList<Int>()
        scanEpisodeNumbers(t, numbers)
        for (n in numbers) {
            if (n == episode) return MATCH
        }
        if (inBatch) return UNKNOWN
        if (sawEpisode || numbers.isNotEmpty() || sawBatch) return MISMATCH

        // 4. Season-only label for another season ("S02" pack, "Season 2") when the season is known.
        if (season != null) {
            if (hasOtherSeasonOnly(t, season)) return MISMATCH
        }
        return UNKNOWN
    }

    private fun parseSxxEyy(t: String, start: Int): Pair<Int, Int>? {
        val len = t.length
        var p = start + 1
        val sStart = p
        while (p < len && t[p].isDigit() && p - sStart < 2) p++
        if (p == sStart) return null
        val sVal = t.substring(sStart, p).toIntOrNull() ?: return null
        if (p < len && (t[p] == ' ' || t[p] == '-')) p++
        if (p >= len || t[p] != 'e') return null
        p++
        val eStart = p
        while (p < len && t[p].isDigit() && p - eStart < 4) p++
        if (p == eStart || (p < len && t[p].isLetterOrDigit())) return null
        val eVal = t.substring(eStart, p).toIntOrNull() ?: return null
        return sVal to eVal
    }

    private fun parseNxNN(t: String, start: Int): Pair<Int, Int>? {
        val len = t.length
        var p = start
        while (p < len && t[p].isDigit() && p - start < 2) p++
        if (p == start || p >= len || t[p] != 'x') return null
        val sVal = t.substring(start, p).toIntOrNull() ?: return null
        p++
        val eStart = p
        while (p < len && t[p].isDigit() && p - eStart < 4) p++
        if (p - eStart < 2 || (p < len && t[p].isLetterOrDigit())) return null
        val eVal = t.substring(eStart, p).toIntOrNull() ?: return null
        return sVal to eVal
    }

    private fun scanEpisodeNumbers(t: String, out: MutableList<Int>) {
        val len = t.length
        var i = 0
        while (i < len) {
            // #12
            if (t[i] == '#') {
                val p = i + 1
                var end = p
                while (end < len && t[end].isDigit() && end - p < 4) end++
                if (end > p && (end == len || !t[end].isLetterOrDigit())) {
                    t.substring(p, end).toIntOrNull()?.let { out.add(it) }
                }
            }
            // " - 12" or "^- 12"
            if (t[i] == '-' && (i == 0 || t[i - 1].isWhitespace())) {
                var p = i + 1
                if (p < len && t[p].isWhitespace()) {
                    while (p < len && t[p].isWhitespace()) p++
                    val numStart = p
                    while (p < len && t[p].isDigit() && p - numStart < 4) p++
                    if (p > numStart) {
                        var after = p
                        if (after + 1 < len && t[after] == 'v' && t[after + 1].isDigit()) after += 2
                        val okEnd = after >= len || t[after].isWhitespace() || t[after] == '[' || t[after] == '(' || t[after] == '.'
                        if (okEnd) t.substring(numStart, p).toIntOrNull()?.let { out.add(it) }
                    }
                }
            }
            // ep / episode / e followed by optional sep and digits
            if (t[i] == 'e' && isWordStart(t, i)) {
                val afterKeyword = when {
                    t.startsWith("episode", i) -> i + 7
                    t.startsWith("ep", i) -> i + 2
                    else -> i + 1
                }
                var p = afterKeyword
                if (p < len && (t[p] == ' ' || t[p] == '-' || t[p] == '#')) p++
                val numStart = p
                while (p < len && t[p].isDigit() && p - numStart < 4) p++
                if (p > numStart && (p == len || !t[p].isLetterOrDigit())) {
                    t.substring(numStart, p).toIntOrNull()?.let { out.add(it) }
                }
            }
            i++
        }
    }

    private fun hasOtherSeasonOnly(t: String, wantedSeason: Int): Boolean {
        val len = t.length
        var i = 0
        while (i < len) {
            if (t[i] == 's' && isWordStart(t, i)) {
                var p = when {
                    t.startsWith("season", i) -> {
                        var q = i + 6
                        if (q < len && (t[q] == ' ' || t[q] == '-')) q++
                        q
                    }
                    else -> i + 1
                }
                val numStart = p
                while (p < len && t[p].isDigit() && p - numStart < 2) p++
                if (p > numStart && (p == len || !t[p].isLetterOrDigit())) {
                    // Make sure it's not followed by e<digit>
                    var q = p
                    if (q < len && (t[q] == ' ' || t[q] == '-')) q++
                    val followedByEp = q + 1 < len && t[q] == 'e' && t[q + 1].isDigit()
                    if (!followedByEp) {
                        val s = t.substring(numStart, p).toIntOrNull()
                        if (s != null && s != wantedSeason) return true
                    }
                }
            }
            i++
        }
        return false
    }

    private fun isWordStart(s: String, idx: Int): Boolean =
        idx == 0 || !s[idx - 1].isLetterOrDigit()

    private fun looksLikeResolutionOrYear(n: Int): Boolean =
        n == 480 || n == 576 || n == 720 || n == 1080 || n == 2160 || n in 1900..2100

    private fun containsWord(text: String, word: String): Boolean {
        var from = 0
        while (true) {
            val i = text.indexOf(word, from)
            if (i < 0) return false
            val startOk = i == 0 || !text[i - 1].isLetterOrDigit()
            val end = i + word.length
            val endOk = end >= text.length || !text[end].isLetterOrDigit()
            if (startOk && endOk) return true
            from = i + 1
        }
    }
}
