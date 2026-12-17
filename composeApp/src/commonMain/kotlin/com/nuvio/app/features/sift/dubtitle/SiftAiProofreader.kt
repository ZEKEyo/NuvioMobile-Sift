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
 * Runs asynchronously on a single serialized IO worker in the 30–50 s look-ahead buffer BEFORE
 * cues hit the screen:
 *  - Fixes anime jargon & ASR mishearings ("tuning exams" -> "Chunin exams",
 *    "guinea in" -> "Genin", "since it's" -> "Sensei", "pushier eyebrows" -> "bushier eyebrows")
 *    using the show title, AniList cast/jargon, and the single closest aligned reference line.
 *  - Strictly guarded: uses word-level LCS alignment + per-token phonetic/glossary verification
 *    so refusals, commentary, or translated-subtitle rewrites are rejected while genuine ASR
 *    fixes pass cleanly.
 *  - Gracefully no-ops on Android or older iPhones without Apple Intelligence.
 */
internal object SiftAiProofreader {
    private const val SYSTEM_INSTRUCTIONS =
        "You are a precise subtitle proofreader for English-dubbed anime. " +
            "Fix ONLY obvious speech-to-text mishearings (character names, Japanese anime terms like Sensei/Chunin/Genin/Jutsu, homophones, grammar slips, and punctuation). " +
            "NEVER reword, summarize, censor, or replace the English dub wording with a different translation. " +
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
        val alignedReferenceLines: List<String>,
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
        if (!shouldProofread(flat)) return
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
                alignedReferenceLines = alignedReferenceLines.take(1),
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
            for (w in tokenizeLower(term)) out.add(w)
        }
        return out
    }

    /**
     * Skip ultra-short trivial interjections ("Huh?", "Yeah.", "Yes, sir."), SFX/signs, and
     * two-speaker dash cues unless they look mangled.
     */
    internal fun shouldProofread(flatCue: String): Boolean {
        if (flatCue.length < 6) return false
        if (flatCue.startsWith("[") || flatCue.startsWith("(") || flatCue.startsWith("♪") || flatCue.startsWith("- ")) {
            return false
        }
        val words = flatCue.split(' ').filter { it.isNotBlank() }
        if (words.size >= 3) return true
        // Proofread 1-2 word cues only if they contain a non-common/possibly misheard word ("isense", "Highly", "Gaisensei").
        return words.any { w ->
            val clean = w.trim { !it.isLetter() }.lowercase()
            clean.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(clean)
        }
    }

    private fun buildPrompt(req: Request): String = buildString {
        req.showTitle?.let { appendLine("Show: $it") }
        if (req.glossaryTerms.isNotEmpty()) {
            appendLine("Glossary: ${req.glossaryTerms.take(30).joinToString(", ")}")
        }
        req.alignedReferenceLines.firstOrNull()?.let { line ->
            appendLine("Translated reference nearby (for names/terms/context only, keep English dub wording): ${line.take(120)}")
        }
        req.previousCue?.let { appendLine("Previous line: ${it.take(100)}") }
        append("Spoken line to proofread: ")
        append(req.rawCue)
    }

    /**
     * Strict safety validator: accepts ONLY clean, single-cue corrections that preserve the spoken
     * dub's structure and wording via word-level LCS alignment + phonetic/glossary verification,
     * rejecting AI refusals, explanations, or translated-subtitle rewrites.
     */
    internal fun validateProposal(
        original: String,
        rawProposal: String?,
        allowedContextTerms: Set<String> = emptySet(),
    ): String? {
        if (rawProposal.isNullOrBlank()) return null
        var cleaned = rawProposal.trim()
        // Strip leading markdown/label prefixes if the small model included one.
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
        // Only reject refusal/meta phrases that were NOT already present in the original dub line!
        if (REFUSAL_MARKERS.any { marker -> lower.contains(marker) && !origLower.contains(marker) }) {
            return null
        }

        // Tight length ratio guard (slightly wider only for very short <18-char cues like "Guys and safe!" -> "Guy Sensei!").
        val ratio = cleaned.length.toDouble() / original.length.coerceAtLeast(1)
        val allowedRatio = if (original.length < 18) 0.55..1.55 else 0.65..1.40
        if (ratio !in allowedRatio) return null

        val origWords = tokenizeLower(original)
        val propWords = tokenizeLower(cleaned)
        if (propWords.isEmpty()) return null

        // Pure punctuation / capitalization fix -> always safe!
        if (origWords == propWords) {
            return stripDoubleTrailingPunct(cleaned)
        }

        // Word-level LCS alignment: verify that only a small, justified set of tokens changed.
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

        val allowedContextLower = if (allowedContextTerms.isEmpty()) {
            emptySet()
        } else {
            allowedContextTerms.mapTo(HashSet()) { it.lowercase() }
        }

        if (origWords.size >= 4) {
            val maxPropChanged = max(2, (origWords.size * 0.35).toInt())
            val maxOrigChanged = max(2, (origWords.size * 0.40).toInt())
            if (unmatchedProp.size > maxPropChanged || unmatchedOrig.size > maxOrigChanged) return null
            if (lcsLen.toDouble() / origWords.size < 0.55) return null
        } else {
            if (abs(propWords.size - origWords.size) > 1) return null
            if (unmatchedProp.size > 2) return null
            // Short cue must keep at least one literal or phonetically close anchor word from the original.
            val hasAnchor = lcsLen >= 1 || unmatchedProp.any { pw ->
                isPhoneticallyCloseToAny(pw, unmatchedOrig, unmatchedOrigMerged)
            }
            if (!hasAnchor) return null
        }

        // Every newly introduced word must be justified as either:
        // 1) Phonetically/orthographically close to an unmatched original word (or adjacent merged pair),
        // 2) An explicit glossary term or non-common anime proper noun/jargon term replacing an unmatched token, OR
        // 3) A tiny grammatical glue word ("his", "her", "the", "a", "an") paired with a non-common ASR garble fix.
        val hasNonCommonOrigGarble = unmatchedOrig.any { ow -> ow.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(ow) }
        for (pw in unmatchedProp) {
            val closeToOrig = isPhoneticallyCloseToAny(pw, unmatchedOrig, unmatchedOrigMerged)
            val isContextOrJargon = pw in allowedContextLower ||
                (pw.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(pw) && unmatchedOrig.isNotEmpty())
            val isGarbleSplitGlue = hasNonCommonOrigGarble && pw in GARBLE_SPLIT_GLUE_WORDS && unmatchedProp.size >= 2
            if (!closeToOrig && !isContextOrJargon && !isGarbleSplitGlue) {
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
        if (editDistance(proposed, orig, maxDist + 1) <= maxDist) return true
        if (propSkel.length >= 2 && abs(proposed.length - orig.length) <= 3) {
            val origSkel = consonantSkeleton(orig)
            if (origSkel == propSkel || (propSkel.length >= 3 && origSkel.contains(propSkel))) return true
        }
        if (minLen >= 5 && hasSharedSubstring(proposed, orig, 4)) return true
        return false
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
            .split(WHITESPACE_REGEX)
            .map { it.trim { c -> !c.isLetterOrDigit() && c != '\'' } }
            .filter { it.isNotEmpty() }

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val GARBLE_SPLIT_GLUE_WORDS = setOf("his", "her", "my", "our", "the", "a", "an", "to", "of", "in", "it", "is")
    private val STRIP_PREFIXES = listOf(
        "Corrected:", "Corrected line:", "Proofread:", "Output:", "Subtitle:", "Line:",
    )
    private val REFUSAL_MARKERS = listOf(
        "i cannot", "i can't", "i'm sorry, i", "as an ai", "here is the corrected",
        "here's the corrected", "sure,", "certainly,", "note:", "explanation:",
        "cannot assist", "inappropriate", "harmful", "safety",
    )
}
