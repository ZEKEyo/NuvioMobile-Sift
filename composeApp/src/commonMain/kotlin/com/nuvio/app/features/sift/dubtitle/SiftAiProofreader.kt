package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.features.sift.runSiftAiProofread
import com.nuvio.app.features.sift.siftAiProofreaderStatus
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Free, zero-API-key, 100% on-device AI dubtitle proofreader backed by Apple's built-in
 * iOS 26/27 `FoundationModels` (`SystemLanguageModel`, ~3B parameters on Neural Engine).
 *
 * Surgical & zero-hallucination design:
 *  - Only triggers on cues with an actual ASR anomaly (unknown/garbled word, missing apostrophe,
 *    or word acoustically near a glossary term) — never touches already-clean English dub lines.
 *  - Only passes glossary terms acoustically relevant to the cue (never dumping 30 cast names
 *    that tempt a 3B model into injecting unspoken character names or Japanese honorifics).
 *  - Strictly forbids inserting unspoken words, adding `-kun`/`-san`/`Sensei`, swapping one valid
 *    character name for another, or replacing words with acoustically unrelated words.
 */
internal object SiftAiProofreader {
    private const val SYSTEM_INSTRUCTIONS =
        "You are a strict subtitle proofreader for English-dubbed anime. " +
            "Fix ONLY clearly misheard speech-to-text words (phonetically similar anime names/terms, homophones, missing apostrophes, capitalization, or punctuation). " +
            "NEVER add character names, honorifics (Sensei, -kun, -san, -chan), or words that were not spoken. " +
            "NEVER replace one character name with another, and NEVER reword accurate English dub phrasing. " +
            "If the spoken line is already accurate, return it unchanged. " +
            "Output ONLY the single corrected subtitle line with no quotes, labels, or explanations."

    private data class Request(
        val sessionEpoch: Int,
        val startUs: Long,
        val endUs: Long,
        val rawCue: String,
        val previousCue: String?,
        val showTitle: String?,
        val glossaryTerms: List<String>,
        val relevantGlossary: List<String>,
        val alignedReferenceLines: List<String>,
        val hasUnknownGarble: Boolean,
        val epoch: Int,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val queue = Channel<Request>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Volatile
    private var workerStarted = false

    @Volatile
    private var epoch = 0

    @Volatile
    private var attemptedCount = 0

    @Volatile
    private var improvedCount = 0

    @Volatile
    private var rejectedCount = 0

    fun statusCode(): String = runCatching { siftAiProofreaderStatus() }.getOrDefault("unavailable")

    fun statusSummary(): String {
        val code = statusCode()
        val label = when (code) {
            "available" -> "Apple Intelligence 3B ready"
            "apple_intelligence_disabled" -> "Apple Intelligence disabled in iOS Settings"
            "model_not_ready" -> "Apple Intelligence model preparing"
            "device_not_eligible" -> "Device not eligible for Apple Intelligence"
            "requires_ios26" -> "Requires iOS 26+ Apple Intelligence"
            else -> "Not available on this platform"
        }
        return "$label (tried=$attemptedCount, improved=$improvedCount, skipped=$rejectedCount)"
    }

    fun resetSession() {
        epoch++
        attemptedCount = 0
        improvedCount = 0
        rejectedCount = 0
    }

    fun enqueue(
        sessionEpoch: Int,
        startUs: Long,
        endUs: Long,
        rawCue: String,
        previousCue: String?,
        showTitle: String?,
        glossaryTerms: List<String>,
        alignedReferenceLines: List<String>,
    ) {
        if (!SiftPreferencesRepository.aiProofreader.value) return
        if (statusCode() != "available") return
        val flat = rawCue.replace('\n', ' ').trim()
        if (!shouldProofread(flat, glossaryTerms)) return
        val cueWords = tokenizeLower(flat)
        val glossaryLower = glossaryTerms.flatMap { tokenizeLower(it) }.toSet()
        val hasUnknownGarble = cueWords.any { w ->
            val base = stripPossessive(w)
            base.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(base) && base !in glossaryLower
        }
        val relevantGlossary = selectRelevantGlossary(cueWords, glossaryTerms)
        ensureWorker()
        queue.trySend(
            Request(
                sessionEpoch = sessionEpoch,
                startUs = startUs,
                endUs = endUs,
                rawCue = flat,
                previousCue = previousCue?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() },
                showTitle = showTitle?.takeIf { it.isNotBlank() },
                glossaryTerms = glossaryTerms,
                relevantGlossary = relevantGlossary,
                alignedReferenceLines = alignedReferenceLines.take(1),
                hasUnknownGarble = hasUnknownGarble,
                epoch = epoch,
            ),
        )
    }

    private fun ensureWorker() {
        if (workerStarted) return
        workerStarted = true
        scope.launch {
            for (req in queue) {
                if (req.epoch != epoch || !AutoDubtitle.active || !SiftPreferencesRepository.aiProofreader.value) {
                    continue
                }
                attemptedCount++
                val prompt = buildPrompt(req)
                val proposed = runCatching { runSiftAiProofread(SYSTEM_INSTRUCTIONS, prompt) }.getOrNull()
                if (req.epoch != epoch || !AutoDubtitle.active) continue
                val allowedTerms = buildAllowedContextTerms(req)
                val accepted = validateProposal(req.rawCue, proposed, allowedTerms)
                if (accepted != null && accepted != req.rawCue) {
                    val applied = AutoDubtitle.applyProofreadResult(
                        epoch = req.sessionEpoch,
                        startUs = req.startUs,
                        endUs = req.endUs,
                        expectedOriginalFlat = req.rawCue,
                        improvedText = accepted,
                    )
                    if (applied) {
                        improvedCount++
                        if (improvedCount <= 15 || improvedCount % 10 == 0) {
                            SiftDiagnostics.record(
                                "Proofreader",
                                "\"${req.rawCue.take(50)}\" -> \"${accepted.take(50)}\"",
                            )
                        }
                    }
                } else if (proposed != null && accepted == null) {
                    rejectedCount++
                }
            }
        }
    }

    private fun buildAllowedContextTerms(req: Request): Set<String> {
        val out = HashSet<String>()
        for (term in req.glossaryTerms) {
            for (w in tokenizeLower(term)) out.add(stripPossessive(w))
        }
        return out
    }

    /**
     * Surgical trigger: returns true ONLY when [flatCue] shows an actual ASR anomaly (an unknown
     * non-common word not already in the glossary, a word acoustically close to a glossary term,
     * a missing-apostrophe plural/possessive, or an adjacent duplicate). Clean normal English lines
     * skip the 3B model completely so it never hallucinates names or honorifics onto them.
     */
    internal fun shouldProofread(flatCue: String, glossaryTerms: List<String> = emptyList()): Boolean {
        if (flatCue.length < 6) return false
        if (flatCue.startsWith("[") || flatCue.startsWith("(") || flatCue.startsWith("♪") || flatCue.startsWith("- ")) {
            return false
        }
        val words = tokenizeLower(flatCue)
        if (words.isEmpty()) return false
        val glossaryLower = HashSet<String>(glossaryTerms.size * 2)
        for (term in glossaryTerms) {
            for (t in tokenizeLower(term)) glossaryLower.add(stripPossessive(t))
        }

        // 1) Adjacent duplicate / stuttered tokens.
        for (i in 1 until words.size) {
            if (words[i] == words[i - 1] && words[i].length >= 3) return true
        }
        // 2) Unknown non-common word not already a valid glossary term (e.g. "Shamiti", "isense", "ninjas").
        for (w in words) {
            val base = stripPossessive(w)
            if (base.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(base) && base !in glossaryLower) {
                return true
            }
        }
        // 3) Common word acoustically close to a show glossary/jargon term (e.g. "tuning" ~ "chunin").
        if (glossaryLower.isNotEmpty()) {
            for (w in words) {
                val base = stripPossessive(w)
                if (base.length < 4 || base in glossaryLower) continue
                for (g in glossaryLower) {
                    if (g.length < 4 || g == base) continue
                    if (isAcousticallyCloseSingle(base, g)) return true
                }
            }
        }
        return false
    }

    private fun selectRelevantGlossary(cueWords: List<String>, glossaryTerms: List<String>): List<String> {
        if (glossaryTerms.isEmpty() || cueWords.isEmpty()) return emptyList()
        val cueBases = cueWords.map(::stripPossessive)
        val out = ArrayList<String>(8)
        for (term in glossaryTerms) {
            val termWords = tokenizeLower(term).map(::stripPossessive)
            val relevant = termWords.any { tw ->
                tw.length >= 3 && cueBases.any { cw ->
                    cw == tw || (cw.length >= 4 && tw.length >= 4 && isAcousticallyCloseSingle(cw, tw))
                }
            }
            if (relevant) {
                out.add(term)
                if (out.size >= 8) break
            }
        }
        return out
    }

    private fun buildPrompt(req: Request): String = buildString {
        req.showTitle?.let { appendLine("Show: $it") }
        if (req.relevantGlossary.isNotEmpty()) {
            appendLine("Possible matching names/terms: ${req.relevantGlossary.joinToString(", ")}")
        }
        // Only pass a translated reference line when there is an actual unknown garbled word.
        if (req.hasUnknownGarble) {
            req.alignedReferenceLines.firstOrNull()?.let { line ->
                appendLine("Reference context (spelling only — do NOT add unspoken names or honorifics): ${line.take(100)}")
            }
        }
        req.previousCue?.let { appendLine("Previous line: ${it.take(80)}") }
        append("Spoken line to proofread: ")
        append(req.rawCue)
    }

    /**
     * Strict zero-hallucination safety validator:
     * - Forbids inserting ANY unspoken words (kills ", Sensei", ", Lee", ", Sasuke", ", Izumi-kun").
     * - Forbids swapping an already-valid glossary character name for a different name ("Kana's" -> "Migi's").
     * - Forbids adding Japanese honorifics ("-kun", "-san", "-chan", "-sama") absent from original.
     * - Requires EVERY substituted word (including glossary names!) to be acoustically/phonetically
     *   justified against the unmatched original word(s).
     */
    internal fun validateProposal(
        original: String,
        rawProposal: String?,
        allowedContextTerms: Set<String> = emptySet(),
    ): String? {
        if (rawProposal.isNullOrBlank()) return null
        var cleaned = rawProposal.trim()
        for (prefix in STRIP_PREFIXES) {
            if (cleaned.startsWith(prefix, ignoreCase = true)) {
                cleaned = cleaned.substring(prefix.length).trim()
            }
        }
        val lines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        cleaned = lines.first()
        cleaned = cleaned.trim('"', '“', '”', '`').trim()
        if (cleaned.isEmpty() || cleaned.length > 140) return null

        val origLower = original.lowercase()
        val lower = cleaned.lowercase()
        if (REFUSAL_MARKERS.any { marker -> lower.contains(marker) && !origLower.contains(marker) }) {
            return null
        }
        // Reject newly injected Japanese honorific suffixes ("-kun", "-san", "-chan", "-sama") or doubled hyphenated words ("Sensei-sensei").
        if (JAPANESE_HONORIFIC_SUFFIX_REGEX.containsMatchIn(cleaned) && !JAPANESE_HONORIFIC_SUFFIX_REGEX.containsMatchIn(original)) {
            return null
        }
        if (HYPHEN_DOUBLED_WORD_REGEX.containsMatchIn(cleaned) && !HYPHEN_DOUBLED_WORD_REGEX.containsMatchIn(original)) {
            return null
        }

        // Preserve terminal punctuation if original ended with sentence punctuation and LLM dropped it.
        val origEnd = original.trimEnd().lastOrNull()
        if (origEnd != null && origEnd in ".?!…" && cleaned.last() !in ".?!…") {
            cleaned += origEnd
        }

        val ratio = cleaned.length.toDouble() / original.length.coerceAtLeast(1)
        val allowedRatio = if (original.length < 18) 0.55..1.50 else 0.68..1.35
        if (ratio !in allowedRatio) return null

        val origWords = tokenizeLower(original)
        val propWords = tokenizeLower(cleaned)
        if (propWords.isEmpty()) return null

        // Pure punctuation / capitalization fix -> always safe!
        if (origWords == propWords) {
            return stripDoubleTrailingPunct(cleaned)
        }

        // Word-level LCS alignment.
        val (origMatched, propMatched) = computeWordLcsMask(origWords, propWords)
        val lcsLen = origMatched.count { it }
        val unmatchedOrig = ArrayList<String>()
        val unmatchedOrigMerged = ArrayList<String>()
        for (i in origWords.indices) {
            if (!origMatched[i]) {
                unmatchedOrig.add(origWords[i])
                if (i + 1 < origWords.size && !origMatched[i + 1]) {
                    unmatchedOrigMerged.add(origWords[i] + origWords[i + 1])
                }
            }
        }
        val unmatchedProp = ArrayList<String>()
        for (j in propWords.indices) {
            if (!propMatched[j]) unmatchedProp.add(propWords[j])
        }

        // RULE A: ZERO UNSPOKEN WORD INSERTIONS!
        // If every original word already matched, no new words may ever be added.
        if (unmatchedOrig.isEmpty() && unmatchedProp.isNotEmpty()) return null

        // RULE B: NEVER GROW WORD COUNT unless splitting a single fused garbled word (e.g. "isense" -> "his sensei", "highly" -> "hi lee").
        if (propWords.size > origWords.size) {
            if (propWords.size - origWords.size > 1) return null
            if (unmatchedOrig.size != 1 || unmatchedProp.size != 2) return null
            val fusedOrig = unmatchedOrig[0]
            val mergedProp = unmatchedProp[0] + unmatchedProp[1]
            if (!isClosePair(mergedProp, consonantSkeleton(mergedProp), fusedOrig)) return null
        }

        val allowedContextLower = if (allowedContextTerms.isEmpty()) {
            emptySet()
        } else {
            allowedContextTerms.mapTo(HashSet()) { stripPossessive(it.lowercase()) }
        }

        // RULE C: NEVER swap an already-valid glossary character name (e.g. "Kana's") for another word ("Migi's")!
        for (ow in unmatchedOrig) {
            val base = stripPossessive(ow)
            if (base.length >= 3 && base in allowedContextLower) {
                // Only allow apostrophe/possessive normalization on the SAME character name ("Kana" <-> "Kana's").
                val sameCharacterKept = unmatchedProp.any { pw -> stripPossessive(pw) == base }
                if (!sameCharacterKept) return null
            }
        }

        // Edit budget check.
        if (origWords.size >= 4) {
            val maxPropChanged = max(2, (origWords.size * 0.35).toInt())
            val maxOrigChanged = max(2, (origWords.size * 0.40).toInt())
            if (unmatchedProp.size > maxPropChanged || unmatchedOrig.size > maxOrigChanged) return null
            if (lcsLen.toDouble() / origWords.size < 0.55) return null
        } else {
            if (abs(propWords.size - origWords.size) > 1) return null
            if (unmatchedProp.size > 2) return null
        }

        // RULE D: EVERY introduced word MUST be acoustically/phonetically justified against the
        // unmatched original word(s) — NEVER allowing "him" -> "Izumi", "sir" -> "Sensei",
        // or "everybody" -> "everyone"!
        val joinedOrig = unmatchedOrig.joinToString("")
        val joinedProp = unmatchedProp.joinToString("")
        val multiWordAcousticMatch = unmatchedOrig.size >= 2 &&
            unmatchedProp.size <= unmatchedOrig.size &&
            isJoinedSpanAcousticMatch(joinedOrig, joinedProp)

        val hasNonCommonOrigGarble = unmatchedOrig.any { ow ->
            val b = stripPossessive(ow)
            b.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(b)
        }
        for (pw in unmatchedProp) {
            val closeToOrig = isPhoneticallyCloseToAny(pw, unmatchedOrig, unmatchedOrigMerged)
            val isGarbleSplitGlue = hasNonCommonOrigGarble && pw in GARBLE_SPLIT_GLUE_WORDS && unmatchedProp.size >= 2
            if (!closeToOrig && !multiWordAcousticMatch && !isGarbleSplitGlue) {
                return null
            }
        }

        return stripDoubleTrailingPunct(cleaned)
    }

    private fun stripDoubleTrailingPunct(text: String): String =
        if (text.endsWith(",.") || text.endsWith(",…")) {
            text.dropLast(2) + text.last()
        } else {
            text
        }

    private fun stripPossessive(word: String): String =
        if (word.length >= 4 && word.endsWith("'s")) word.dropLast(2) else word

    private fun isAcousticallyCloseSingle(a: String, b: String): Boolean {
        if (a == b) return true
        val minLen = min(a.length, b.length)
        if (minLen < 4 || abs(a.length - b.length) > 2) return false
        if (editDistance(a, b, 3) <= 2) return true
        if (minLen >= 5 && hasSharedSubstring(a, b, 4)) return true
        val ca = coarsePhoneticSkeleton(a)
        val cb = coarsePhoneticSkeleton(b)
        return ca.length >= 3 && ca == cb && a[0] == b[0]
    }

    private fun isPhoneticallyCloseToAny(
        proposed: String,
        unmatchedOrig: List<String>,
        unmatchedOrigMerged: List<String>,
    ): Boolean {
        val propSkel = consonantSkeleton(proposed)
        for (ow in unmatchedOrig) {
            if (isClosePair(proposed, propSkel, ow)) return true
        }
        for (merged in unmatchedOrigMerged) {
            if (isClosePair(proposed, propSkel, merged)) return true
        }
        return false
    }

    private fun isClosePair(proposed: String, propSkel: String, orig: String): Boolean {
        val minLen = min(proposed.length, orig.length)
        val maxDist = if (minLen >= 4) 2 else 1
        // Never treat two unrelated 3-letter words ("him" vs "her" is 2 edits; maxDist=1 allows "aye"->"eye").
        if (editDistance(proposed, orig, maxDist + 1) <= maxDist) {
            // Guard against synonym swaps on long common words like "everybody" <-> "everyone" (dist=4 anyway)
            // or short function words like "his" <-> "him" unless there's strong overlap.
            if (minLen <= 3 && proposed[0] != orig[0] && proposed.takeLast(2) != orig.takeLast(2)) {
                return false
            }
            return true
        }
        if (minLen >= 4 && abs(proposed.length - orig.length) <= 3) {
            val origSkel = consonantSkeleton(orig)
            if (propSkel.length >= 2 && (origSkel == propSkel || (propSkel.length >= 3 && origSkel.contains(propSkel)))) {
                return true
            }
            val propCoarse = coarsePhoneticSkeleton(proposed)
            val origCoarse = coarsePhoneticSkeleton(orig)
            if (propCoarse.length >= 3 && propCoarse == origCoarse && abs(proposed.length - orig.length) <= 2) {
                return true
            }
        }
        if (minLen >= 5 && !SiftSentenceRefiner.isCommonEnglishWord(proposed) && hasSharedSubstring(proposed, orig, 4)) {
            return true
        }
        return false
    }

    /**
     * Checks acoustic alignment of a multi-word phonetic split/merge like `"guysandsafe"` -> `"guysensei"`
     * or `"guineain"` -> `"genin"`.
     */
    private fun isJoinedSpanAcousticMatch(joinedOrig: String, joinedProp: String): Boolean {
        if (joinedOrig.length < 5 || joinedProp.length < 5) return false
        if (abs(joinedOrig.length - joinedProp.length) > 3) return false
        if (joinedOrig[0] != joinedProp[0]) return false
        val skelOrig = coarsePhoneticSkeleton(joinedOrig)
        val skelProp = coarsePhoneticSkeleton(joinedProp)
        if (skelProp.length < 3 || skelOrig.length < 3) return false
        if (skelOrig == skelProp) return true
        return isSubsequence(skelProp, skelOrig) && abs(skelOrig.length - skelProp.length) <= 2
    }

    private fun isSubsequence(small: String, big: String): Boolean {
        var i = 0
        var j = 0
        while (i < small.length && j < big.length) {
            if (small[i] == big[j]) i++
            j++
        }
        return i == small.length
    }

    private fun hasSharedSubstring(a: String, b: String, len: Int): Boolean {
        if (a.length < len || b.length < len) return false
        for (i in 0..a.length - len) {
            val sub = a.substring(i, i + len)
            if (b.contains(sub)) return true
        }
        return false
    }

    private fun computeWordLcsMask(a: List<String>, b: List<String>): Pair<BooleanArray, BooleanArray> {
        val m = a.size
        val n = b.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (a[i] == b[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    max(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        val maskA = BooleanArray(m)
        val maskB = BooleanArray(n)
        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                a[i] == b[j] -> {
                    maskA[i] = true
                    maskB[j] = true
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        return maskA to maskB
    }

    private fun consonantSkeleton(lower: String): String {
        val sb = StringBuilder(lower.length)
        var prev = '\u0000'
        for (i in lower.indices) {
            val mapped = when (val c = lower[i]) {
                'c', 'q' -> 'k'
                'z' -> 's'
                'w' -> 'v'
                'y' -> if (i == 0) 'y' else continue
                'a', 'e', 'i', 'o', 'u', 'h' -> continue
                else -> if (c.isLetter()) c else continue
            }
            if (mapped != prev) {
                sb.append(mapped)
                prev = mapped
            }
        }
        return sb.toString()
    }

    /**
     * Coarse acoustic skeleton merging confusable ASR consonant classes:
     * `m/n -> n`, `t/d/ch/j -> t`, `p/b/f/v -> p`, `k/g/q -> k`, `s/z/sh -> s`, `l/r -> l`.
     * Matches "shamiti" ("snt") <-> "shinichi" ("snt") while rejecting "him" ("n") <-> "izumi" ("sn").
     */
    internal fun coarsePhoneticSkeleton(lower: String): String {
        val sb = StringBuilder(lower.length)
        var prev = '\u0000'
        var i = 0
        while (i < lower.length) {
            val c = lower[i]
            val next = if (i + 1 < lower.length) lower[i + 1] else '\u0000'
            val mapped = when {
                c == 'c' && next == 'h' -> {
                    i++
                    't'
                }
                c == 's' && next == 'h' -> {
                    i++
                    's'
                }
                c == 't' && next == 'h' -> {
                    i++
                    't'
                }
                c == 'p' && next == 'h' -> {
                    i++
                    'p'
                }
                c in "mn" -> 'n'
                c in "tdj" -> 't'
                c in "pbfvw" -> 'p'
                c in "kgcq" -> 'k'
                c in "szx" -> 's'
                c in "lr" -> 'l'
                else -> {
                    i++
                    continue
                }
            }
            if (mapped != prev) {
                sb.append(mapped)
                prev = mapped
            }
            i++
        }
        return sb.toString()
    }

    private fun editDistance(a: String, b: String, cap: Int): Int {
        val m = a.length
        val n = b.length
        if (abs(m - n) >= cap) return cap
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            var rowMin = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                val v = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin >= cap) return cap
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    private fun tokenizeLower(text: String): List<String> =
        text.lowercase()
            .replace('’', '\'')
            .split(WHITESPACE_REGEX)
            .map { it.trim { c -> !c.isLetterOrDigit() && c != '\'' } }
            .filter { it.isNotEmpty() }

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val JAPANESE_HONORIFIC_SUFFIX_REGEX = Regex("\\b[a-zA-Z]{2,}-(?:kun|san|chan|sama|sensei|dono)\\b", RegexOption.IGNORE_CASE)
    private val HYPHEN_DOUBLED_WORD_REGEX = Regex("\\b([a-zA-Z]{3,})-\\1\\b", RegexOption.IGNORE_CASE)
    private val GARBLE_SPLIT_GLUE_WORDS = setOf("his", "her", "my", "our", "the", "a", "an", "to", "of", "in", "it", "is")
    private val STRIP_PREFIXES = listOf(
        "Corrected:", "Corrected line:", "Proofread:", "Output:", "Subtitle:", "Line:",
    )
    private val REFUSAL_MARKERS = listOf(
        "i cannot", "i can't", "i'm sorry, i", "as an ai", "here is the corrected",
        "here's the corrected", "sure,", "certainly,", "note:", "explanation:",
        "cannot assist", "inappropriate", "harmful", "safety",
    )

    private const val SUMMARY_INSTRUCTIONS =
        "You summarize skipped movie/TV dialogue for a family-friendly viewer. " +
        "Write ONE or TWO short, family-friendly sentences explaining only the plot-relevant information " +
        "from the dialogue lines provided. Do not describe graphic or explicit details. " +
        "If there is no meaningful plot dialogue, reply exactly: No important dialogue was missed."

    /**
     * Generates a 1–2 sentence family-friendly plot summary of skipped dialogue using the
     * free on-device Apple Intelligence 3B model (iOS 26+). Returns null if unavailable or refused.
     */
    fun summarizeSkippedScene(dialogueLines: List<String>): String? {
        if (siftAiProofreaderStatus() != "available") return null
        val useful = dialogueLines
            .map { it.trim() }
            .filter { it.length >= 4 && !it.startsWith("[") && !it.startsWith("(") }
            .take(18)
        if (useful.isEmpty()) return "No important dialogue was missed."
        val prompt = buildString {
            appendLine("Summarize the plot points from these skipped dialogue lines in 1–2 short family-friendly sentences:")
            useful.forEach { appendLine("- $it") }
        }
        val raw = runCatching { runSiftAiProofread(SUMMARY_INSTRUCTIONS, prompt) }.getOrNull()
            ?.trim()
            ?.trim('"', '“', '”')
            ?: return null
        if (raw.length < 8 || raw.length > 260) return null
        val lower = raw.lowercase()
        if (REFUSAL_MARKERS.any { it in lower }) return null
        return raw
    }
}
