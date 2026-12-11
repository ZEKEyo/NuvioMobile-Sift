package com.nuvio.app.features.sift.dubtitle

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.features.player.AddonSubtitle
import com.nuvio.app.features.sift.CleanCue
import com.nuvio.app.features.sift.HeardWord
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.min
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Nuvio Sift Auto-Generated Dubtitle:
 *
 * Uses the on-device speech recogniser's look-ahead transcription (20–30 s ahead of playback)
 * to generate clean, formatted, 2-line English dubtitles in real time whenever no matching
 * dubtitle file exists.
 *
 * When original episode subtitles are available (built-in or addon), [setReferenceCues] indexes
 * character names / proper nouns and sentence punctuation so names (e.g. Gon, Killua, Hisoka,
 * Naruto, Konoha) and `?` / `!` / `...` punctuation are restored accurately.
 */
internal object AutoDubtitle {
    const val URL = "sift-auto://dubtitle"
    const val ID = "sift-autodub"

    val ADDON_SUBTITLE = AddonSubtitle(
        id = ID,
        url = URL,
        language = "eng",
        display = "Auto-generated dubtitle (AI)",
        addonName = "Nuvio Sift",
        label = "Auto-generated dubtitle (AI)",
        title = "Auto-generated dubtitle (AI)",
    )

    private val refLock = SynchronizedObject()
    private var referenceCues: List<RefCue> = emptyList()
    private var globalProperNouns: Map<String, String> = emptyMap()
    private var globalProperList: List<String> = emptyList()

    private data class RecordedCue(
        val startUs: Long,
        val endUs: Long,
        val text: String,
    )

    private val transcriptLock = SynchronizedObject()
    private val recordedCues = LinkedHashMap<Long, RecordedCue>()

    @Volatile
    var lastExportedSrt: String? = null
        private set

    fun clearTranscript() {
        synchronized(transcriptLock) {
            recordedCues.clear()
        }
    }

    fun recordedCueCount(): Int = synchronized(transcriptLock) { recordedCues.size }

    /** Builds a standard numbered `.srt` file from all formatted cues captured during this session. */
    fun exportSrt(): Pair<String, Int> {
        val snapshot = synchronized(transcriptLock) {
            recordedCues.values.sortedBy { it.startUs }
        }
        if (snapshot.isEmpty()) return "" to 0
        val sb = StringBuilder(snapshot.size * 64)
        snapshot.forEachIndexed { idx, cue ->
            val endUs = if (cue.endUs > cue.startUs + 200_000L) cue.endUs else cue.startUs + 1_500_000L
            sb.append(idx + 1).append('\n')
            sb.append(formatSrtTime(cue.startUs)).append(" --> ").append(formatSrtTime(endUs)).append('\n')
            sb.append(cue.text).append("\n\n")
        }
        val srt = sb.toString()
        lastExportedSrt = srt
        return srt to snapshot.size
    }

    private fun formatSrtTime(us: Long): String {
        val ms = (us / 1_000L).coerceAtLeast(0L)
        val h = ms / 3_600_000L
        val m = (ms / 60_000L) % 60L
        val s = (ms / 1_000L) % 60L
        val rem = ms % 1_000L
        return "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')},${rem.toString().padStart(3, '0')}"
    }

    private data class RefCue(
        val startUs: Long,
        val endUs: Long,
        val endingPunct: String?,
        val properNouns: List<String>,
        val lowerWords: Set<String>,
    )

    private val activeState = MutableStateFlow(false)
    val isActiveFlow: StateFlow<Boolean> = activeState.asStateFlow()

    @Volatile
    var active: Boolean = false
        set(value) {
            field = value
            activeState.value = value
            if (!value) lineState.value = null
        }

    private val lineState = MutableStateFlow<String?>(null)
    val line: StateFlow<String?> = lineState.asStateFlow()

    private const val GAP_US = 680_000L
    private const val MAX_LINE_US = 4_600_000L
    private const val MAX_LINE_CHARS = 42
    private const val MAX_CUE_CHARS = 82
    private const val LEAD_US = 160_000L
    private const val LINGER_US = 850_000L
    private const val NAME_WINDOW_US = 8_000_000L
    private const val PUNCT_WINDOW_US = 3_500_000L
    private const val MAX_RECORDED_CUES = 1_500

    fun clearReference() {
        synchronized(refLock) {
            referenceCues = emptyList()
            globalProperNouns = emptyMap()
            globalProperList = emptyList()
        }
    }

    fun hasReference(): Boolean = synchronized(refLock) { referenceCues.isNotEmpty() }

    /**
     * Indexes proper nouns (character/place names) and ending punctuation from an original
     * episode subtitle track so AI-transcribed dubtitles restore names and punctuation cleanly.
     */
    fun setReferenceCues(cues: List<CleanCue>) {
        if (cues.isEmpty()) return
        val midSentenceCounts = HashMap<String, Int>()
        val capitalizedForm = HashMap<String, String>()
        val lowercaseSeen = HashSet<String>()
        val parsedRefs = ArrayList<RefCue>(cues.size)

        for (cue in cues) {
            val plain = CleanCue.stripTags(cue.text).replace('\n', ' ').trim()
            if (plain.isEmpty()) continue
            val endingPunct = when {
                plain.endsWith("?!") || plain.endsWith("!?") -> "?!"
                plain.endsWith("...") || plain.endsWith("…") -> "…"
                plain.endsWith("?") -> "?"
                plain.endsWith("!") -> "!"
                else -> null
            }
            val cueProper = ArrayList<String>(4)
            val cueLowerWords = HashSet<String>()
            val rawTokens = plain.split(WHITESPACE_REGEX)
            var sentenceStart = true
            for (raw in rawTokens) {
                val cleaned = raw.trim { !it.isLetterOrDigit() && it != '\'' && it != '-' }
                if (cleaned.length >= 2) {
                    val lower = cleaned.lowercase()
                    cueLowerWords.add(lower)
                    val firstIsUpper = cleaned[0].isUpperCase()
                    val isAllCaps = cleaned.length > 2 && cleaned.all { !it.isLetter() || it.isUpperCase() }
                    if (firstIsUpper && !isAllCaps && lower !in COMMON_TITLE_WORDS) {
                        if (!sentenceStart) {
                            midSentenceCounts[lower] = (midSentenceCounts[lower] ?: 0) + 1
                            capitalizedForm[lower] = cleaned
                            cueProper.add(cleaned)
                        } else if (cleaned.length >= 4 && lower !in COMMON_SENTENCE_STARTERS) {
                            if (lower !in capitalizedForm) capitalizedForm[lower] = cleaned
                            cueProper.add(cleaned)
                        }
                    } else if (!firstIsUpper) {
                        lowercaseSeen.add(lower)
                    }
                }
                sentenceStart = raw.endsWith('.') || raw.endsWith('?') || raw.endsWith('!') ||
                    raw.endsWith('…') || raw.endsWith('"') || raw.endsWith(':')
            }
            parsedRefs.add(
                RefCue(
                    startUs = cue.startUs,
                    endUs = cue.endUs,
                    endingPunct = endingPunct,
                    properNouns = cueProper.distinct(),
                    lowerWords = cueLowerWords,
                ),
            )
        }

        // Keep proper nouns that appeared capitalized mid-sentence (and aren't ordinary lowercase words).
        val globals = HashMap<String, String>()
        for ((lower, count) in midSentenceCounts) {
            if (lower !in lowercaseSeen || count >= 3) {
                val form = capitalizedForm[lower] ?: continue
                if (form.length >= 3) globals[lower] = form
            }
        }
        synchronized(refLock) {
            referenceCues = parsedRefs.sortedBy { it.startUs }
            globalProperNouns = globals
            globalProperList = globals.values.toList()
        }
    }

    /** Updates the currently visible formatted caption from look-ahead [words] at [playheadUs]. */
    fun update(words: List<HeardWord>, playheadUs: Long, censor: ((String) -> String)? = null) {
        if (!active) return
        if (words.isEmpty()) {
            lineState.value = null
            return
        }
        val sorted = words.sortedBy { it.startUs }
        var shownWords: List<HeardWord>? = null
        var cueStart = 0L
        var cueEnd = 0L
        var currentChars = 0
        val bucket = ArrayList<HeardWord>(16)

        fun closeBucket() {
            if (bucket.isNotEmpty()) {
                val cueWords = bucket.toList()
                val formatted = formatCue(
                    words = cueWords,
                    startUs = cueWords.first().startUs,
                    endUs = cueWords.last().endUs,
                    censor = null, // keep raw transcript clean for SRT export; censor on display below
                )
                if (formatted.isNotEmpty()) {
                    synchronized(transcriptLock) {
                        if (recordedCues.size < MAX_RECORDED_CUES) {
                            recordedCues[cueStart / 400_000L] = RecordedCue(cueStart, cueEnd, formatted)
                        }
                    }
                }
                if (playheadUs >= cueStart - LEAD_US && playheadUs <= cueEnd + LINGER_US) {
                    shownWords = cueWords
                }
            }
            bucket.clear()
            currentChars = 0
        }

        for (w in sorted) {
            val len = w.text.length
            val breaks = bucket.isEmpty() ||
                w.startUs - cueEnd > GAP_US ||
                w.endUs - cueStart > MAX_LINE_US ||
                currentChars + 1 + len > MAX_CUE_CHARS
            if (breaks) {
                closeBucket()
                cueStart = w.startUs
            } else {
                currentChars += 1
            }
            bucket.add(w)
            currentChars += len
            cueEnd = w.endUs
        }
        closeBucket()

        val activeWords = shownWords
        if (activeWords == null) {
            lineState.value = null
            return
        }
        val formatted = formatCue(
            words = activeWords,
            startUs = activeWords.first().startUs,
            endUs = activeWords.last().endUs,
            censor = censor,
        )
        lineState.value = formatted
    }

    /** Formats a single spoken cue using contractions, proper-noun alignment, punctuation, and 2-line wrap. */
    internal fun formatCue(
        words: List<HeardWord>,
        startUs: Long,
        endUs: Long,
        censor: ((String) -> String)? = null,
    ): String {
        val (localProper, globalMap, globalList, matchedPunct) = synchronized(refLock) {
            val localNames = LinkedHashSet<String>()
            val spokenSet = words.map { it.text.lowercase() }.toSet()
            var bestPunct: String? = null
            var bestPunctOverlap = -1
            for (ref in referenceCues) {
                if (ref.startUs > endUs + NAME_WINDOW_US) break
                if (ref.endUs < startUs - NAME_WINDOW_US) continue
                localNames.addAll(ref.properNouns)
                if (
                    ref.endingPunct != null &&
                    ref.endUs >= startUs - PUNCT_WINDOW_US &&
                    ref.startUs <= endUs + PUNCT_WINDOW_US
                ) {
                    val overlap = spokenSet.count { it in ref.lowerWords }
                    if (overlap > bestPunctOverlap) {
                        bestPunctOverlap = overlap
                        bestPunct = ref.endingPunct
                    }
                }
            }
            Quad(localNames.toList(), globalProperNouns, globalProperList, bestPunct)
        }

        val tokens = ArrayList<String>(words.size)
        for (i in words.indices) {
            val raw = words[i].text.trim()
            if (raw.isEmpty()) continue
            val lower = raw.lowercase()
            var token = CONTRACTIONS[lower] ?: if (lower == "i" || lower.startsWith("i'")) {
                "I" + lower.drop(1)
            } else {
                lower
            }

            // 1) Exact match against local or episode proper nouns.
            val exactLocal = localProper.firstOrNull { it.equals(lower, ignoreCase = true) }
            val exactGlobal = globalMap[lower]
            if (exactLocal != null) {
                token = exactLocal
            } else if (exactGlobal != null) {
                token = exactGlobal
            } else if (lower.length >= 3 && lower !in COMMON_STOP_AND_SHORT) {
                // 2) Fuzzy edit-distance match against local reference names within ±8 s.
                val fuzzyLocal = findClosestProperNoun(lower, localProper, allowShort = true)
                val fuzzyGlobal = if (fuzzyLocal == null && lower.length >= 5) {
                    findClosestProperNoun(lower, globalList, allowShort = false)
                } else {
                    null
                }
                if (fuzzyLocal != null) {
                    token = fuzzyLocal
                } else if (fuzzyGlobal != null) {
                    token = fuzzyGlobal
                }
            }
            tokens.add(token)
        }

        if (tokens.isEmpty()) return ""
        tokens[0] = tokens[0].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        var joined = tokens.joinToString(" ")
        if (censor != null) joined = censor(joined)

        // Punctuation: prefer aligned reference cue punctuation, else infer question vs statement.
        val lastChar = joined.lastOrNull()
        if (lastChar != null && lastChar !in ".?!…") {
            val firstLower = tokens.first().lowercase()
            val punct = when {
                matchedPunct != null -> matchedPunct
                firstLower in QUESTION_STARTERS && tokens.size >= 2 -> "?"
                else -> "."
            }
            joined += punct
        }

        return wrapBalancedTwoLines(joined)
    }

    private fun wrapBalancedTwoLines(text: String): String {
        if (text.length <= MAX_LINE_CHARS) return text
        val mid = text.length / 2
        var bestSplit = -1
        var bestDist = Int.MAX_VALUE
        for (i in text.indices) {
            if (text[i] == ' ') {
                val left = i
                val right = text.length - i - 1
                if (left <= MAX_LINE_CHARS && right <= MAX_LINE_CHARS) {
                    val dist = abs(i - mid)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestSplit = i
                    }
                }
            }
        }
        if (bestSplit > 0) {
            return text.substring(0, bestSplit) + "\n" + text.substring(bestSplit + 1)
        }
        // Fallback: split at last space before MAX_LINE_CHARS.
        val split = text.lastIndexOf(' ', MAX_LINE_CHARS)
        return if (split > 0) {
            text.substring(0, split) + "\n" + text.substring(split + 1)
        } else {
            text
        }
    }

    private fun findClosestProperNoun(lower: String, candidates: List<String>, allowShort: Boolean): String? {
        if (candidates.isEmpty()) return null
        val maxDist = when {
            lower.length >= 6 -> 2
            lower.length >= 4 -> 1
            allowShort && lower.length == 3 -> 1
            else -> return null
        }
        var best: String? = null
        var bestDist = maxDist + 1
        for (cand in candidates) {
            val candLower = cand.lowercase()
            if (abs(candLower.length - lower.length) > maxDist) continue
            // Require same starting letter for short words to prevent false swaps like "not" -> "Gon".
            if (lower.length <= 4 && candLower.firstOrNull() != lower.firstOrNull()) continue
            val d = levenshtein(lower, candLower, bestDist)
            if (d < bestDist) {
                bestDist = d
                best = cand
            }
        }
        return best
    }

    private fun levenshtein(a: String, b: String, cap: Int): Int {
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

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private val WHITESPACE_REGEX = Regex("\\s+")

    private val CONTRACTIONS = mapOf(
        "im" to "I'm", "ive" to "I've", "ill" to "I'll", "id" to "I'd",
        "dont" to "don't", "cant" to "can't", "wont" to "won't", "didnt" to "didn't",
        "doesnt" to "doesn't", "isnt" to "isn't", "arent" to "aren't", "wasnt" to "wasn't",
        "werent" to "weren't", "wouldnt" to "wouldn't", "couldnt" to "couldn't", "shouldnt" to "shouldn't",
        "havent" to "haven't", "hasnt" to "hasn't", "hadnt" to "hadn't",
        "thats" to "that's", "whats" to "what's", "whos" to "who's", "wheres" to "where's",
        "hes" to "he's", "shes" to "she's", "its" to "it's", "youre" to "you're",
        "theyre" to "they're", "weve" to "we've", "youve" to "you've", "theyve" to "they've",
        "theres" to "there's", "heres" to "here's", "lets" to "let's", "aint" to "ain't",
        "youll" to "you'll", "theyll" to "they'll", "well" to "well", "youd" to "you'd",
    )

    private val QUESTION_STARTERS = setOf(
        "what", "what's", "where", "where's", "when", "why", "who", "who's", "how",
        "do", "does", "did", "don't", "doesn't", "didn't",
        "are", "is", "was", "were", "aren't", "isn't", "wasn't", "weren't",
        "can", "could", "would", "will", "should", "can't", "couldn't", "wouldn't", "won't",
        "have", "has", "had", "haven't", "hasn't",
    )

    private val COMMON_TITLE_WORDS = setOf(
        "i", "i'm", "i've", "i'll", "i'd", "the", "and", "but", "for", "nor", "not", "you",
        "your", "this", "that", "what", "when", "where", "who", "why", "how", "yes", "no",
        "hey", "oh", "ah", "uh", "um", "ok", "okay", "sir", "ma'am", "mr", "mrs", "ms", "dr",
        "wait", "stop", "come", "look", "listen", "sorry", "please", "thanks", "thank", "well",
    )

    private val COMMON_SENTENCE_STARTERS = setOf(
        "this", "that", "there", "these", "those", "here", "what", "when", "where", "which",
        "while", "then", "than", "they", "them", "their", "your", "have", "just", "from",
        "with", "will", "would", "could", "should", "about", "after", "before", "because",
        "never", "always", "maybe", "really", "actually", "going", "don't", "can't", "won't",
    )

    private val COMMON_STOP_AND_SHORT = setOf(
        "the", "and", "for", "are", "but", "not", "you", "all", "can", "had", "her", "was",
        "one", "our", "out", "day", "get", "has", "him", "his", "how", "man", "new", "now",
        "old", "see", "two", "way", "who", "did", "its", "let", "put", "say", "she", "too",
        "use", "come", "good", "just", "know", "like", "look", "make", "more", "most", "much",
        "need", "only", "over", "said", "same", "some", "take", "tell", "than", "that", "them",
        "then", "they", "this", "time", "very", "want", "well", "were", "what", "when", "will",
        "with", "work", "your", "here", "from", "have", "been", "into", "don't", "can't",
    )
}

/** On-player formatted caption overlay when Auto-generated dubtitle is selected. */
@Composable
internal fun AutoDubtitleCaption(modifier: Modifier = Modifier) {
    val active by AutoDubtitle.isActiveFlow.collectAsStateWithLifecycle()
    if (!active) return
    val text by AutoDubtitle.line.collectAsStateWithLifecycle()
    val line = text?.takeIf { it.isNotBlank() } ?: return
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Text(
            text = line,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .background(Color(0x8A000000), RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            style = TextStyle(
                color = Color.White,
                fontSize = 18.sp,
                lineHeight = 23.sp,
                fontWeight = FontWeight.SemiBold,
                shadow = Shadow(color = Color.Black, offset = Offset(1.5f, 1.5f), blurRadius = 4f),
            ),
        )
    }
}
