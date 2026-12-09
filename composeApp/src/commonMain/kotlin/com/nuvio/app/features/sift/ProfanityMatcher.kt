package com.nuvio.app.features.sift

/**
 * Sift profanity matcher, ported from NuvioTV-Sift for Kotlin Multiplatform.
 *
 * Uses a linear O(n) scanner rather than a backtracking regex so it stays fast and never risks
 * overflowing iOS's 512 KB worker thread stacks.
 *
 * "*" at the end of an entry allows any suffix, at the start any prefix; plain entries are whole
 * words. Words already masked by the source (f**k, s***, b!tch, ****) count as swears too.
 */
class ProfanityMatcher(
    mild: Boolean,
    moderate: Boolean,
    strong: Boolean,
    blasphemy: Boolean,
) {
    private val exactWords: Set<String>
    private val prefixPatterns: List<String> // word*
    private val suffixPatterns: List<String> // *word
    private val containsPatterns: List<String> // *word*
    private val multiWordPhrases: List<List<String>>

    init {
        val rawWords = mutableListOf<String>()
        if (mild) rawWords.addAll(MILD)
        if (moderate) rawWords.addAll(MODERATE)
        if (strong) rawWords.addAll(STRONG)
        if (blasphemy) rawWords.addAll(BLASPHEMY)

        val exact = HashSet<String>()
        val prefix = mutableListOf<String>()
        val suffix = mutableListOf<String>()
        val contains = mutableListOf<String>()
        val phrases = mutableListOf<List<String>>()

        for (entry in rawWords) {
            val trimmed = entry.trim().lowercase()
            if (trimmed.isEmpty()) continue
            val hasLeading = trimmed.startsWith("*")
            val hasTrailing = trimmed.endsWith("*")
            val core = trimmed.removePrefix("*").removeSuffix("*")
            if (core.isEmpty()) continue

            if (core.any { it.isWhitespace() }) {
                phrases.add(core.split(WHITESPACE).filter { it.isNotEmpty() })
            } else {
                when {
                    hasLeading && hasTrailing -> contains.add(core)
                    hasLeading -> suffix.add(core)
                    hasTrailing -> prefix.add(core)
                    else -> exact.add(core)
                }
            }
        }

        exactWords = exact
        prefixPatterns = prefix.sortedByDescending { it.length }
        suffixPatterns = suffix.sortedByDescending { it.length }
        containsPatterns = contains.sortedByDescending { it.length }
        multiWordPhrases = phrases.sortedByDescending { it.sumOf(String::length) }
    }

    /** Character ranges [start, endExclusive) of every swear in [text]. */
    fun find(text: CharSequence?): List<IntRange> {
        if (text.isNullOrEmpty()) return emptyList()
        val len = text.length
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < len) {
            if (i > 0 && text[i - 1].isLetterOrDigit()) {
                i++
                continue
            }

            // 1. Multi-word phrases (e.g. "oh my god", "jesus christ")
            val phraseEnd = matchMultiWordPhrase(text, i)
            if (phraseEnd > i) {
                out.add(i until phraseEnd)
                i = phraseEnd
                continue
            }

            val ch = text[i]

            // 2. Standalone asterisk runs: *** or ****
            if (ch == '*') {
                var j = i
                while (j < len && text[j] == '*') j++
                if (j - i >= 3 && (j == len || !text[j].isLetterOrDigit())) {
                    out.add(i until j)
                    i = j
                    continue
                }
                i++
                continue
            }

            if (ch.isLetter()) {
                // 3. Already-masked swears: f**k, sh*t, b!tch
                val maskedEnd = matchMaskedSwear(text, i)
                if (maskedEnd > i) {
                    out.add(i until maskedEnd)
                    i = maskedEnd
                    continue
                }

                // 4. Regular words & wildcard words
                val wordEnd = matchWord(text, i)
                if (wordEnd > i) {
                    out.add(i until wordEnd)
                    i = wordEnd
                    continue
                }

                // Skip past this word's letters/digits to avoid redundant checks inside the word
                var j = i + 1
                while (j < len && text[j].isLetterOrDigit()) j++
                i = j
                continue
            }

            i++
        }
        return out
    }

    fun contains(text: CharSequence?): Boolean = find(text).isNotEmpty()

    /** Replaces every non-whitespace character of each swear with '*', keeping everything else. */
    fun censor(text: String): String {
        val hits = find(text)
        if (hits.isEmpty()) return text
        val chars = text.toCharArray()
        for (range in hits) {
            for (idx in range) {
                if (!chars[idx].isWhitespace()) chars[idx] = '*'
            }
        }
        return chars.concatToString()
    }

    /** True when the text is a swear on its own, e.g. a single recognised word. */
    fun isSwearWord(word: String): Boolean = contains(word)

    private fun matchMultiWordPhrase(text: CharSequence, start: Int): Int {
        if (multiWordPhrases.isEmpty()) return -1
        val len = text.length
        for (phrase in multiWordPhrases) {
            var pos = start
            var matched = true
            for (wordIndex in phrase.indices) {
                if (wordIndex > 0) {
                    val sepStart = pos
                    while (pos < len && (text[pos].isWhitespace() || text[pos] == '-')) pos++
                    if (pos == sepStart) {
                        matched = false
                        break
                    }
                }
                val part = phrase[wordIndex]
                if (pos + part.length > len) {
                    matched = false
                    break
                }
                for (k in part.indices) {
                    if (text[pos + k].lowercaseChar() != part[k]) {
                        matched = false
                        break
                    }
                }
                if (!matched) break
                pos += part.length
            }
            if (matched && (pos == len || !text[pos].isLetterOrDigit())) {
                return pos
            }
        }
        return -1
    }

    private fun matchMaskedSwear(text: CharSequence, start: Int): Int {
        val len = text.length
        var letters1 = 0
        var pos = start
        while (pos < len && text[pos].isLetter() && letters1 < 4) {
            letters1++
            pos++
        }
        if (letters1 !in 1..3 || pos >= len) return -1

        // Pattern A: \p{L}{1,3}[*#@$%!]{2,}\p{L}{0,3}
        if (isMaskSymbol(text[pos])) {
            val maskStart = pos
            while (pos < len && isMaskSymbol(text[pos])) pos++
            val maskLen = pos - maskStart
            if (maskLen >= 2) {
                var letters2 = 0
                while (pos < len && text[pos].isLetter() && letters2 < 4) {
                    letters2++
                    pos++
                }
                if (letters2 <= 3 && (pos == len || !text[pos].isLetterOrDigit())) {
                    return pos
                }
            }
            // Pattern B: \p{L}{1,3}\*\p{L}{1,4}
            if (maskLen == 1 && text[maskStart] == '*') {
                var posB = maskStart + 1
                var letters2 = 0
                while (posB < len && text[posB].isLetter() && letters2 < 5) {
                    letters2++
                    posB++
                }
                if (letters2 in 1..4 && (posB == len || !text[posB].isLetterOrDigit())) {
                    return posB
                }
            }
        }
        return -1
    }

    private fun matchWord(text: CharSequence, start: Int): Int {
        val len = text.length
        var letterEnd = start
        while (letterEnd < len && text[letterEnd].isLetter()) letterEnd++

        // Extended end allows apostrophes inside/after suffix (e.g. "fuckin'", "bitch's")
        var extEnd = letterEnd
        while (extEnd < len && (text[extEnd].isLetter() || text[extEnd] == '\'')) extEnd++
        // Trim trailing apostrophe if not followed by a letter? In ProfanityMatcher.java,
        // [\p{L}']* allows trailing apostrophe (e.g. "fuckin'"), so only check right boundary.
        // Avoid consuming a closing quote when the word itself has no trailing wildcard.
        val pureValidBoundary = letterEnd == len || !text[letterEnd].isLetterOrDigit()
        val extValidBoundary = extEnd == len || !text[extEnd].isLetterOrDigit()

        if (pureValidBoundary && letterEnd > start) {
            val pureLower = text.substring(start, letterEnd).lowercase()
            if (pureLower in exactWords) return letterEnd
            for (s in suffixPatterns) {
                if (pureLower.endsWith(s)) return letterEnd
            }
        }

        if (extValidBoundary && extEnd > start) {
            val extLower = text.substring(start, extEnd).lowercase()
            for (p in prefixPatterns) {
                if (extLower.startsWith(p)) return trimQuoteEnd(text, start, extEnd, p.length)
            }
            // Contains (*word*): prefix before core must be letters only (no apostrophe before core)
            for (c in containsPatterns) {
                val idx = extLower.indexOf(c)
                if (idx >= 0 && !extLower.substring(0, idx).contains('\'')) {
                    return trimQuoteEnd(text, start, extEnd, idx + c.length)
                }
            }
        }
        return -1
    }

    /** Keep internal apostrophes like "bitch's" or "fuckin'", but don't swallow a closing quote `'fuck'`. */
    private fun trimQuoteEnd(text: CharSequence, start: Int, end: Int, minLen: Int): Int {
        var e = end
        if (e - start > minLen && text[e - 1] == '\'' && start > 0 && text[start - 1] == '\'') {
            e--
        }
        return e
    }

    companion object {
        /** Invisible marker the Sift addon puts on the exact stretch of a swear. */
        const val MUTE_MARK: Char = '\u2060'

        private val WHITESPACE = Regex("\\s+")

        val MILD = listOf(
            "damn", "damned", "dammit", "damnit", "hell", "crap*", "ass", "arse", "piss*",
            "bloody", "bugger*", "badass", "smartass", "dumbass", "jackass", "butthole",
        )
        val MODERATE = listOf(
            "*shit*", "*bitch*", "bastard*", "*asshole*", "arsehole*", "dick", "dicks",
            "dickhead*", "douche*", "goddamn*", "goddam", "prick*", "twat*", "wank*", "bollocks",
            "slut*", "whore*", "cock", "cocks", "cocksuck*", "pussy", "pussies", "tits", "titties",
            "skank*",
        )
        val STRONG = listOf(
            "*fuck*", "*fuk*", "fck*", "fcuk*", "effing", "cunt*", "motherf*", "nigger*",
            "nigga*", "faggot*", "fag", "fags", "retard", "retarded", "spic", "spics", "chink*",
            "kike*", "tranny", "dyke*", "wetback*",
        )
        val BLASPHEMY = listOf(
            "oh my god", "my god", "jesus christ", "jesus", "christ", "god", "omg",
        )

        private val STANDARD = ProfanityMatcher(
            mild = false,
            moderate = true,
            strong = true,
            blasphemy = false,
        )

        /** Default filter: moderate + strong. */
        fun standard(): ProfanityMatcher = STANDARD

        private fun isMaskSymbol(c: Char): Boolean =
            c == '*' || c == '#' || c == '@' || c == '$' || c == '%' || c == '!'
    }
}
