package com.nuvio.app.features.sift.dubtitle

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import kotlin.math.max
import kotlin.math.min
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Nuvio Sift Auto-Generated Dubtitle (AI):
 *
 * Uses deep look-ahead transcription (up to 50 s ahead of playback) to display complete,
 * rock-solid 1- or 2-line English dubtitles — never popping in word by word.
 *
 * Inspired by DubTitlerr's alignment pipeline (adapted for real-time on-device playback):
 * - Mines a per-episode glossary of character/place names & multi-word terms from available
 *   English subtitles (built-in MKV or addon) and restores single-word & 2-word phonetic splits.
 * - Estimates timing offset between the translated subtitle and English dub audio.
 * - Snaps high-overlap lines to human-formatted reference text and restores punctuation,
 *   internal clause commas, multi-speaker dashes, contractions, sound effects (`[sighs]`, `♪`),
 *   and on-screen signs/titles.
 * - Filters ASR repetition/hallucination artifacts and exports clean `.srt` transcripts for the
 *   shared Sift Dubtitle Cache.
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

    val AI_CAPTIONS_SUBTITLE = AddonSubtitle(
        id = ID,
        url = URL,
        language = "eng",
        display = "AI Live Captions",
        addonName = "Nuvio Sift",
        label = "AI Live Captions",
        title = "AI Live Captions",
    )

    fun addonSubtitle(isAnime: Boolean): AddonSubtitle =
        if (isAnime) ADDON_SUBTITLE else AI_CAPTIONS_SUBTITLE

    fun displayName(isAnime: Boolean): String =
        if (isAnime) "Auto-generated dubtitle (AI)" else "AI Live Captions"

    private data class RefCue(
        val startUs: Long,
        val endUs: Long,
        val rawPlain: String,
        val endingPunct: String?,
        val isTwoSpeaker: Boolean,
        val inlineSfx: String?,
        val properNouns: List<String>,
        val multiWordNames: List<String>,
        val contentWords: List<String>,
        val contentWordSet: Set<String>,
        val lowerWords: Set<String>,
    )

    private data class OverlayCue(
        val startUs: Long,
        val endUs: Long,
        val text: String,
        val isSign: Boolean,
    )

    private data class BuiltCue(
        val startUs: Long,
        val endUs: Long,
        val words: List<HeardWord>,
        val formattedRaw: String,
        val isComplete: Boolean,
        val isSnapped: Boolean = false,
    )

    private data class FormattedCueResult(
        val text: String,
        val isSnapped: Boolean,
    )

    private data class RecordedCue(
        val startUs: Long,
        val endUs: Long,
        val text: String,
    )

    private val refLock = SynchronizedObject()
    private var referenceCues: List<RefCue> = emptyList()
    private var overlayCuesByBucket = LinkedHashMap<Long, OverlayCue>()
    private var overlayCuesSorted: List<OverlayCue> = emptyList()
    private var globalProperNouns: Map<String, String> = emptyMap()
    private var globalProperList: List<String> = emptyList()
    private var globalMultiWordNames: List<Pair<List<String>, String>> = emptyList()
    private var showGlossaryNouns: Map<String, String> = emptyMap()
    private var showGlossaryList: List<String> = emptyList()
    private var episodeJargon: Set<String> = emptySet()
    private var learnedCorrections: Map<String, String> = emptyMap()
    private var referenceVersion: Int = 0
    private var estimatedRefOffsetUs: Long = 0L
    private var lastOffsetSampleWords: Int = 0

    private val speakerLock = SynchronizedObject()
    private val speakerBreakUs = ArrayList<Long>()

    private val buildLock = SynchronizedObject()
    private var cachedWordCount: Int = -1
    private var cachedFirstUs: Long = Long.MIN_VALUE
    private var cachedLastUs: Long = Long.MIN_VALUE
    private var cachedCoveredBucket: Long = Long.MIN_VALUE
    private var cachedRefVersion: Int = -1
    private var cachedCues: List<BuiltCue> = emptyList()
    private val committedCues = ArrayList<BuiltCue>()
    private var committedUntilUs: Long = Long.MIN_VALUE
    private var lockedCueStartUs: Long = Long.MIN_VALUE
    private var lockedCueEndUs: Long = Long.MIN_VALUE
    private var lockedDisplayText: String? = null
    private var lastPlayheadUs: Long = Long.MIN_VALUE
    private var sessionEpoch: Int = 0

    internal fun currentSessionEpoch(): Int = synchronized(buildLock) { sessionEpoch }

    private val transcriptLock = SynchronizedObject()
    private val recordedCues = LinkedHashMap<Long, RecordedCue>()

    @Volatile
    var lastExportedSrt: String? = null
        private set

    fun clearTranscript() {
        synchronized(transcriptLock) {
            recordedCues.clear()
        }
        synchronized(buildLock) {
            committedCues.clear()
            committedUntilUs = Long.MIN_VALUE
            cachedWordCount = -1
            cachedCues = emptyList()
            sessionEpoch++
        }
        synchronized(speakerLock) {
            speakerBreakUs.clear()
        }
        SiftAiProofreader.resetSession()
    }

    /** Records an acoustic speaker-change timestamp (from voice pitch/timbre shift). */
    fun recordSpeakerBreak(startUs: Long) {
        if (startUs < 0L) return
        synchronized(speakerLock) {
            if (speakerBreakUs.size >= 400) speakerBreakUs.removeAt(0)
            speakerBreakUs.add(startUs)
        }
        synchronized(refLock) { referenceVersion++ }
    }

    /** Installs cast/character names fetched from AniList (or episode metadata) — works with zero subtitles. */
    fun setShowGlossary(names: Collection<String>) {
        if (names.isEmpty()) return
        val map = HashMap<String, String>()
        for (raw in names) {
            val cleaned = raw.trim()
            if (cleaned.length < 3) continue
            val lower = cleaned.lowercase()
            // Never let common English words (like "Aunt", "Kite", "Palm", "Wing", "Razor")
            // enter the show glossary and hijack ordinary dialogue.
            if (lower !in COMMON_TITLE_WORDS && lower !in COMMON_STOP_AND_SHORT && !SiftSentenceRefiner.isCommonEnglishWord(lower)) {
                map[lower] = cleaned
            }
        }
        if (map.isEmpty()) return
        synchronized(refLock) {
            showGlossaryNouns = map
            showGlossaryList = map.values.toList()
            referenceVersion++
        }
    }

    /** Installs learned `(misheardLower -> trueDubWord)` corrections mined from 90-100% dubtitle matches. */
    fun setLearnedCorrections(corrections: Map<String, String>) {
        synchronized(refLock) {
            learnedCorrections = HashMap(corrections)
            referenceVersion++
        }
    }

    /**
     * Returns up to 45 show character names, episode proper nouns, and anime jargon terms for
     * Parakeet TDT `modified_beam_search` per-stream neural hotword biasing.
     */
    fun currentAsrHotwords(): List<String> = synchronized(refLock) {
        val out = LinkedHashSet<String>(48)
        for (name in showGlossaryList) {
            if (out.size >= 28) break
            if (name.length >= 4) out.add(name)
        }
        for (name in globalProperList) {
            if (out.size >= 38) break
            if (name.length >= 4) out.add(name)
        }
        for (j in episodeJargon) {
            if (out.size >= 45) break
            if (j.length >= 4) out.add(j.replaceFirstChar { it.uppercaseChar() })
        }
        out.toList()
    }

    fun recordedCueCount(): Int = synchronized(transcriptLock) { recordedCues.size }

    /** Builds a standard numbered `.srt` file from all formatted cues captured during this session. */
    fun exportSrt(): Pair<String, Int> {
        val rawSnapshot = synchronized(transcriptLock) {
            recordedCues.values.sortedBy { it.startUs }
        }
        if (rawSnapshot.isEmpty()) return "" to 0
        // Drop overlapping subset duplicates and clamp end timestamps so SRT cues never overlap.
        val cleaned = ArrayList<RecordedCue>(rawSnapshot.size)
        for (cue in rawSnapshot) {
            val prev = cleaned.lastOrNull()
            if (prev != null && cue.startUs < prev.endUs) {
                val prevNorm = prev.text.lowercase().replace(WHITESPACE_REGEX, " ").trim()
                val currNorm = cue.text.lowercase().replace(WHITESPACE_REGEX, " ").trim()
                if (
                    abs(cue.startUs - prev.startUs) <= 1_500_000L &&
                    (prevNorm == currNorm || prevNorm.contains(currNorm) || currNorm.contains(prevNorm))
                ) {
                    if (currNorm.length > prevNorm.length) {
                        cleaned[cleaned.lastIndex] = cue
                    }
                    continue
                }
                val clampedPrevEnd = max(prev.startUs + 200_000L, cue.startUs - 40_000L)
                if (clampedPrevEnd < prev.endUs) {
                    cleaned[cleaned.lastIndex] = prev.copy(endUs = clampedPrevEnd)
                }
            }
            cleaned.add(cue)
        }
        val sb = StringBuilder(cleaned.size * 64)
        cleaned.forEachIndexed { idx, cue ->
            val endUs = if (cue.endUs > cue.startUs + 200_000L) cue.endUs else cue.startUs + 1_500_000L
            sb.append(idx + 1).append('\n')
            sb.append(formatSrtTime(cue.startUs)).append(" --> ").append(formatSrtTime(endUs)).append('\n')
            sb.append(cue.text).append("\n\n")
        }
        val srt = sb.toString()
        lastExportedSrt = srt
        return srt to cleaned.size
    }

    private fun formatSrtTime(us: Long): String {
        val ms = (us / 1_000L).coerceAtLeast(0L)
        val h = ms / 3_600_000L
        val m = (ms / 60_000L) % 60L
        val s = (ms / 1_000L) % 60L
        val rem = ms % 1_000L
        return "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')},${rem.toString().padStart(3, '0')}"
    }

    private val activeState = MutableStateFlow(false)
    val isActiveFlow: StateFlow<Boolean> = activeState.asStateFlow()

    @Volatile
    var active: Boolean = false
        set(value) {
            field = value
            activeState.value = value
            if (!value) {
                lineState.value = null
                resetDisplayLock()
            }
        }

    private val lineState = MutableStateFlow<String?>(null)
    val line: StateFlow<String?> = lineState.asStateFlow()

    private const val GAP_US = 580_000L
    private const val SOFT_GAP_US = 360_000L
    private const val REF_SPLIT_GAP_US = 220_000L
    private const val COMMA_PAUSE_US = 320_000L
    private const val TWO_SPEAKER_PAUSE_US = 240_000L
    private const val MAX_LINE_US = 4_800_000L
    private const val MAX_LINE_CHARS = 42
    private const val MAX_CUE_CHARS = 84
    private const val LEAD_US = 140_000L
    private const val LINGER_US = 750_000L
    private const val COMPLETE_MARGIN_US = 900_000L
    private const val INCOMPLETE_FALLBACK_DELAY_US = 450_000L
    private const val DEDUP_WORD_US = 180_000L
    private const val NAME_WINDOW_US = 10_000_000L
    private const val PUNCT_WINDOW_US = 3_500_000L
    private const val SNAP_WINDOW_US = 2_800_000L
    private const val MAX_REF_OFFSET_US = 15_000_000L
    private const val MAX_RECORDED_CUES = 1_500

    private fun resetDisplayLock() {
        synchronized(buildLock) {
            lockedCueStartUs = Long.MIN_VALUE
            lockedCueEndUs = Long.MIN_VALUE
            lockedDisplayText = null
            lastPlayheadUs = Long.MIN_VALUE
        }
    }

    fun clearReference() {
        synchronized(refLock) {
            referenceCues = emptyList()
            overlayCuesByBucket.clear()
            overlayCuesSorted = emptyList()
            globalProperNouns = emptyMap()
            globalProperList = emptyList()
            globalMultiWordNames = emptyList()
            showGlossaryNouns = emptyMap()
            showGlossaryList = emptyList()
            episodeJargon = emptySet()
            estimatedRefOffsetUs = 0L
            lastOffsetSampleWords = 0
            referenceVersion++
        }
        synchronized(buildLock) {
            cachedWordCount = -1
            cachedCues = emptyList()
            committedCues.clear()
            committedUntilUs = Long.MIN_VALUE
            lockedCueStartUs = Long.MIN_VALUE
            lockedCueEndUs = Long.MIN_VALUE
            lockedDisplayText = null
            sessionEpoch++
        }
        synchronized(speakerLock) {
            speakerBreakUs.clear()
        }
        SiftAiProofreader.resetSession()
    }

    fun hasReference(): Boolean = synchronized(refLock) { referenceCues.isNotEmpty() }

    /**
     * Indexes proper nouns, multi-word anime terms, punctuation, sound effects (`[sighs]`, `♪`),
     * and on-screen signs from an English reference subtitle track.
     *
     * Automatically upgrades when a fuller dialogue track arrives (e.g. a 350-cue dialogue track
     * replacing an earlier 12-cue partial track) while merging signs/SFX from all tracks.
     */
    fun setReferenceCues(cues: List<CleanCue>, replaceExisting: Boolean = false) {
        if (cues.isEmpty()) return
        val midSentenceCounts = HashMap<String, Int>()
        val capitalizedForm = HashMap<String, String>()
        val lowercaseSeen = HashSet<String>()
        val jargonCounts = HashMap<String, Int>()
        val multiWordMap = LinkedHashMap<String, Pair<List<String>, String>>()
        val parsedRefs = ArrayList<RefCue>(cues.size)
        val parsedOverlays = ArrayList<OverlayCue>()

        for (cue in cues) {
            val rawText = cue.text
            val hasAssPosTag = rawText.contains("\\pos(", ignoreCase = true) ||
                rawText.contains("\\move(", ignoreCase = true)
            val hasAssTopTag = rawText.contains("\\an8", ignoreCase = true) ||
                rawText.contains("\\an7", ignoreCase = true) ||
                rawText.contains("\\an9", ignoreCase = true)
            val cleanedLines = CleanCue.stripTags(rawText)
                .replace('\r', '\n')
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (cleanedLines.isEmpty()) continue
            val plain = cleanedLines.joinToString(" ").trim()
            if (plain.isEmpty()) continue

            // Detect standalone sound-effect / song cues: "[sighs]", "(groans)", "♪ ... ♪", "*gasp*"
            val isStandaloneSfx = isStandaloneSfxOrSong(plain)
            val isSign = !isStandaloneSfx && (
                hasAssPosTag ||
                    isLikelyOnScreenSign(plain) ||
                    (hasAssTopTag && plain.length <= 45 && !plain.endsWith('?'))
                )
            if (isStandaloneSfx || isSign) {
                val displayOverlay = if (isSign && !plain.startsWith("[") && !plain.startsWith("♪")) {
                    "[${plain.trim()}]"
                } else {
                    plain
                }
                parsedOverlays.add(
                    OverlayCue(
                        startUs = cue.startUs,
                        endUs = max(cue.endUs, cue.startUs + 1_200_000L),
                        text = displayOverlay,
                        isSign = isSign,
                    ),
                )
                if (isStandaloneSfx || hasAssPosTag) continue
            }

            // Extract optional inline SDH cue (e.g., "[sighs] I can't believe this.")
            val inlineSfx = extractInlineSfx(plain)
            val dialogueOnly = if (inlineSfx != null) {
                plain.replace(inlineSfx, "").replace(WHITESPACE_REGEX, " ").trim()
            } else {
                plain
            }
            if (dialogueOnly.isEmpty()) continue

            val isTwoSpeaker = cleanedLines.size >= 2 &&
                cleanedLines.count { it.startsWith("-") || it.startsWith("–") || it.startsWith("—") } >= 2
            val endingPunct = when {
                dialogueOnly.endsWith("?!") || dialogueOnly.endsWith("!?") -> "?!"
                dialogueOnly.endsWith("...") || dialogueOnly.endsWith("…") -> "…"
                dialogueOnly.endsWith("?") -> "?"
                dialogueOnly.endsWith("!") -> "!"
                else -> null
            }

            val cueProper = ArrayList<String>(4)
            val cueMultiWord = ArrayList<String>(2)
            val cueLowerWords = HashSet<String>()
            val cueContentWords = ArrayList<String>(8)
            val rawTokens = dialogueOnly.split(WHITESPACE_REGEX)
            var sentenceStart = true
            var prevCapWord: String? = null
            var prevCapMidSentence = false

            for (raw in rawTokens) {
                val cleaned = raw.trim { !it.isLetterOrDigit() && it != '\'' && it != '-' }
                var addedCap = false
                if (cleaned.length >= 2) {
                    val lower = cleaned.lowercase()
                    cueLowerWords.add(lower)
                    val normContent = normalizeWord(lower)
                    if (normContent.length >= 3 && normContent !in COMMON_STOP_AND_SHORT) {
                        cueContentWords.add(normContent)
                    }
                    // Capture episode-specific anime jargon even when lowercase (e.g. "sensei", "chunin", "genin", "jutsu").
                    if (normContent.length >= 4 && !SiftSentenceRefiner.isCommonEnglishWord(normContent)) {
                        jargonCounts[normContent] = (jargonCounts[normContent] ?: 0) + 1
                    }
                    val firstIsUpper = cleaned[0].isUpperCase()
                    val isAllCaps = cleaned.length > 2 && cleaned.all { !it.isLetter() || it.isUpperCase() }
                    if (firstIsUpper && !isAllCaps && lower !in COMMON_TITLE_WORDS) {
                        addedCap = true
                        if (!sentenceStart && !SiftSentenceRefiner.isCommonEnglishWord(lower)) {
                            midSentenceCounts[lower] = (midSentenceCounts[lower] ?: 0) + 1
                            capitalizedForm[lower] = cleaned
                            cueProper.add(cleaned)
                        }
                        if (!sentenceStart && prevCapWord != null && (prevCapMidSentence || cleaned.length >= 3)) {
                            val phrase = "$prevCapWord $cleaned"
                            val key = phrase.lowercase()
                            val parts = listOf(prevCapWord.lowercase(), lower)
                            multiWordMap[key] = parts to phrase
                            cueMultiWord.add(phrase)
                        }
                        prevCapWord = cleaned
                        prevCapMidSentence = !sentenceStart
                    } else if (!firstIsUpper) {
                        lowercaseSeen.add(lower)
                    }
                }
                if (!addedCap) {
                    prevCapWord = null
                    prevCapMidSentence = false
                }
                sentenceStart = raw.endsWith('.') || raw.endsWith('?') || raw.endsWith('!') ||
                    raw.endsWith('…') || raw.endsWith('"') || raw.endsWith(':') || raw == "-"
            }

            parsedRefs.add(
                RefCue(
                    startUs = cue.startUs,
                    endUs = cue.endUs,
                    rawPlain = cleanedLines.joinToString("\n"),
                    endingPunct = endingPunct,
                    isTwoSpeaker = isTwoSpeaker,
                    inlineSfx = inlineSfx,
                    properNouns = cueProper.distinct(),
                    multiWordNames = cueMultiWord.distinct(),
                    contentWords = cueContentWords,
                    contentWordSet = cueContentWords.toSet(),
                    lowerWords = cueLowerWords,
                ),
            )
        }

        val globals = HashMap<String, String>()
        for ((lower, count) in midSentenceCounts) {
            if (lower !in lowercaseSeen || count >= 3) {
                val form = capitalizedForm[lower] ?: continue
                if (form.length >= 3) globals[lower] = form
            }
        }
        val rankedJargon = jargonCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(250)
            .mapTo(LinkedHashSet()) { it.key }

        synchronized(refLock) {
            var changed = false
            if (replaceExisting) {
                overlayCuesByBucket.clear()
                overlayCuesSorted = emptyList()
                changed = true
            }
            // Merge newly discovered signs/SFX/song overlays (e.g., from a verified episode track).
            for (ov in parsedOverlays) {
                val bucket = ov.startUs / 400_000L
                if (bucket !in overlayCuesByBucket) {
                    overlayCuesByBucket[bucket] = ov
                    changed = true
                }
            }
            if (changed) {
                overlayCuesSorted = overlayCuesByBucket.values.sortedBy { it.startUs }
            }
            // Upgrade dialogue reference if explicitly replacing with a verified match OR richer track.
            if (parsedRefs.isNotEmpty() && (replaceExisting || parsedRefs.size > referenceCues.size)) {
                referenceCues = parsedRefs.sortedBy { it.startUs }
                globalProperNouns = globals
                globalProperList = globals.values.toList()
                globalMultiWordNames = multiWordMap.values.toList()
                episodeJargon = rankedJargon
                estimatedRefOffsetUs = 0L
                lastOffsetSampleWords = 0
                changed = true
            } else {
                if (rankedJargon.isNotEmpty()) {
                    val mergedJargon = LinkedHashSet(episodeJargon)
                    val beforeSize = mergedJargon.size
                    for (j in rankedJargon) {
                        if (mergedJargon.size >= 250) break
                        mergedJargon.add(j)
                    }
                    if (mergedJargon.size > beforeSize) {
                        episodeJargon = mergedJargon
                        changed = true
                    }
                }
                if (globals.isNotEmpty()) {
                    // Still enrich episode glossary with any new proper nouns from secondary tracks.
                    val mergedGlobals = HashMap(globalProperNouns)
                    var glossaryGrew = false
                    for ((k, v) in globals) {
                        if (k !in mergedGlobals) {
                            mergedGlobals[k] = v
                            glossaryGrew = true
                        }
                    }
                    if (glossaryGrew) {
                        globalProperNouns = mergedGlobals
                        globalProperList = mergedGlobals.values.toList()
                        changed = true
                    }
                }
            }
            if (changed) referenceVersion++
        }
    }

    /**
     * Updates the currently visible formatted caption from look-ahead [words] at [playheadUs].
     *
     * Pass [coveredUntilUs] from the audio listener so incomplete tail sentences wait until
     * their final words arrive — eliminating word-by-word pop-in completely.
     */
    fun update(
        words: List<HeardWord>,
        playheadUs: Long,
        censor: ((String) -> String)? = null,
        coveredUntilUs: Long = Long.MAX_VALUE,
    ) {
        if (!active) return

        // Detect seeks so display lock clears immediately when the user scrubs.
        val jumped = synchronized(buildLock) {
            val prev = lastPlayheadUs
            lastPlayheadUs = playheadUs
            prev != Long.MIN_VALUE && abs(playheadUs - prev) > 2_500_000L
        }
        if (jumped) {
            synchronized(buildLock) {
                lockedCueStartUs = Long.MIN_VALUE
                lockedCueEndUs = Long.MIN_VALUE
                lockedDisplayText = null
                // If the user scrubbed backward before already-committed cues, reset tail builder cleanly.
                if (playheadUs < committedUntilUs - 30_000_000L) {
                    committedCues.clear()
                    committedUntilUs = Long.MIN_VALUE
                    sessionEpoch++
                }
            }
        }

        // Refresh reference-to-dub offset once enough words have been heard.
        maybeEstimateReferenceOffset(words)

        val cues = getOrBuildCues(words, coveredUntilUs)

        // Find the active dialogue cue at playheadUs.
        var activeCue: BuiltCue? = null
        var nextCue: BuiltCue? = null
        for (i in cues.indices) {
            val c = cues[i]
            if (playheadUs >= c.startUs - LEAD_US && playheadUs <= c.endUs + LINGER_US) {
                activeCue = c
                nextCue = cues.getOrNull(i + 1)
            } else if (c.startUs > playheadUs + LINGER_US) {
                if (nextCue == null) nextCue = c
                break
            }
        }

        // If a newer complete cue has already started, hand over cleanly instead of lingering.
        val chosenCue = if (
            nextCue != null &&
            nextCue.isComplete &&
            playheadUs >= nextCue.startUs - LEAD_US
        ) {
            nextCue
        } else {
            activeCue
        }

        if (chosenCue != null) {
            // Whole-line gate: if the cue isn't complete yet, hold off briefly until look-ahead
            // finishes the sentence so words NEVER trickle in one by one!
            val canShow = chosenCue.isComplete ||
                playheadUs >= chosenCue.startUs + INCOMPLETE_FALLBACK_DELAY_US

            if (!canShow) {
                // Keep whatever was locked if still valid; otherwise stay clean while sentence completes.
                val stillLocked = synchronized(buildLock) {
                    if (
                        lockedDisplayText != null &&
                        playheadUs >= lockedCueStartUs - LEAD_US &&
                        playheadUs <= lockedCueEndUs + LINGER_US
                    ) {
                        lockedDisplayText
                    } else {
                        null
                    }
                }
                lineState.value = stillLocked
                return
            }

            // Anti-mutation display lock: once a cue is on screen, never mutate it mid-display.
            val displayText = synchronized(buildLock) {
                if (
                    lockedCueStartUs == chosenCue.startUs &&
                    lockedDisplayText != null &&
                    playheadUs <= lockedCueEndUs + LINGER_US
                ) {
                    lockedDisplayText!!
                } else {
                    val raw = chosenCue.formattedRaw
                    val rendered = if (censor != null) censor(raw) else raw
                    lockedCueStartUs = chosenCue.startUs
                    lockedCueEndUs = chosenCue.endUs
                    lockedDisplayText = rendered
                    rendered
                }
            }
            lineState.value = displayText
            return
        }

        // No spoken dialogue right now: surface any aligned sound-effect / sign / song cue!
        val overlayText = findOverlayCueAt(playheadUs)
        synchronized(buildLock) {
            lockedCueStartUs = Long.MIN_VALUE
            lockedCueEndUs = Long.MIN_VALUE
            lockedDisplayText = null
        }
        lineState.value = if (overlayText != null && censor != null) censor(overlayText) else overlayText
    }

    private fun findOverlayCueAt(playheadUs: Long): String? {
        val (overlays, offsetUs) = synchronized(refLock) { overlayCuesSorted to estimatedRefOffsetUs }
        if (overlays.isEmpty()) return null
        val targetRefUs = playheadUs - offsetUs
        for (ov in overlays) {
            if (ov.startUs > targetRefUs + 200_000L) break
            if (targetRefUs >= ov.startUs - 150_000L && targetRefUs <= ov.endUs + 150_000L) {
                synchronized(transcriptLock) {
                    if (recordedCues.size < MAX_RECORDED_CUES) {
                        val adjStart = max(0L, ov.startUs + offsetUs)
                        val adjEnd = max(adjStart + 800_000L, ov.endUs + offsetUs)
                        recordedCues[adjStart / 400_000L] = RecordedCue(adjStart, adjEnd, ov.text)
                    }
                }
                return wrapBalancedTwoLines(ov.text)
            }
        }
        return null
    }

    private fun getOrBuildCues(words: List<HeardWord>, coveredUntilUs: Long): List<BuiltCue> {
        if (words.isEmpty()) return emptyList()
        val refVer = synchronized(refLock) { referenceVersion }
        val firstUs = words.first().startUs
        val lastUs = words.last().endUs
        val coveredBucket = if (coveredUntilUs == Long.MAX_VALUE) Long.MAX_VALUE else coveredUntilUs / 400_000L

        synchronized(buildLock) {
            if (
                cachedWordCount == words.size &&
                cachedFirstUs == firstUs &&
                cachedLastUs == lastUs &&
                cachedCoveredBucket == coveredBucket &&
                cachedRefVersion == refVer
            ) {
                return cachedCues
            }
        }

        val cleanedAll = sanitizeHeardWords(words)
        if (cleanedAll.isEmpty()) {
            return synchronized(buildLock) { committedCues.toList() }
        }

        // Only bucket words AFTER already-committed sentences so aging words off the left edge
        // of the rolling window NEVER re-buckets old sentences into overlapping shrinking cues!
        val tailStartUs = synchronized(buildLock) { committedUntilUs }
        val cleaned = if (tailStartUs != Long.MIN_VALUE) {
            cleanedAll.filter { it.startUs > tailStartUs + 60_000L }
        } else {
            cleanedAll
        }
        if (cleaned.isEmpty()) {
            val snap = synchronized(buildLock) {
                cachedWordCount = words.size
                cachedFirstUs = firstUs
                cachedLastUs = lastUs
                cachedCoveredBucket = coveredBucket
                cachedRefVersion = refVer
                cachedCues = committedCues.toList()
                cachedCues
            }
            return snap
        }

        val refEndTimesUs = synchronized(refLock) {
            val offset = estimatedRefOffsetUs
            referenceCues.map { it.endUs + offset }
        }
        val breaksSnapshot = synchronized(speakerLock) { speakerBreakUs.sorted() }

        val rawBuckets = ArrayList<List<HeardWord>>()
        var cueStart = 0L
        var cueEnd = 0L
        var currentChars = 0
        val bucket = ArrayList<HeardWord>(16)

        fun flushBucket() {
            if (bucket.isNotEmpty()) {
                rawBuckets.add(bucket.toList())
                bucket.clear()
                currentChars = 0
            }
        }

        for (w in cleaned) {
            val len = w.text.length
            val prevWord = bucket.lastOrNull()
            val gap = if (prevWord == null) 0L else w.startUs - cueEnd
            val prevEndedSentence = prevWord != null && prevWord.text.trimEnd().lastOrNull()?.let { it in ".?!…" } == true
            val speakerChanged = prevWord != null &&
                hasNearbyTimestamp(breaksSnapshot, w.startUs, 220_000L)
            val nearRefBoundary = gap >= REF_SPLIT_GAP_US &&
                bucket.size >= 4 &&
                hasNearbyTimestamp(refEndTimesUs, cueEnd, 450_000L)
            val lengthOrDurBreak = w.endUs - cueStart > MAX_LINE_US || currentChars + 1 + len > MAX_CUE_CHARS
            val naturalBreak = bucket.isEmpty() ||
                prevEndedSentence ||
                speakerChanged ||
                gap > GAP_US ||
                (gap > SOFT_GAP_US && (currentChars >= 38 || cueEnd - cueStart >= 2_600_000L)) ||
                nearRefBoundary
            val breaks = naturalBreak || lengthOrDurBreak
            if (breaks) {
                val carryOver = ArrayList<HeardWord>(2)
                if (!naturalBreak && lengthOrDurBreak && bucket.size >= 4) {
                    // Pull dangling trailing connectors/articles ("or a", "and the", "of") into the next cue.
                    while (carryOver.size < 2 && bucket.size >= 3) {
                        val tail = bucket.last()
                        val tailNorm = normalizeWord(tail.text)
                        if (tailNorm in DANGLING_LINE_END_WORDS && tail.text.lastOrNull()?.let { it !in ",.?!…" } == true) {
                            carryOver.add(0, bucket.removeAt(bucket.lastIndex))
                        } else {
                            break
                        }
                    }
                }
                flushBucket()
                if (carryOver.isNotEmpty()) {
                    for (cw in carryOver) {
                        if (bucket.isNotEmpty()) currentChars += 1
                        bucket.add(cw)
                        currentChars += cw.text.length
                    }
                    cueStart = carryOver.first().startUs
                    cueEnd = carryOver.last().endUs
                    currentChars += 1
                } else {
                    cueStart = w.startUs
                }
            } else {
                currentChars += 1
            }
            bucket.add(w)
            currentChars += len
            cueEnd = w.endUs
        }
        flushBucket()

        val newlyBuilt = ArrayList<BuiltCue>(rawBuckets.size)
        var prevCueEndUs = synchronized(buildLock) { committedCues.lastOrNull()?.endUs ?: Long.MIN_VALUE }
        var prevCueWords = synchronized(buildLock) {
            committedCues.lastOrNull()?.formattedRaw
                ?.lowercase()
                ?.split(WHITESPACE_REGEX)
                ?.map { normalizeWord(it) }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
        }
        for (i in rawBuckets.indices) {
            val cueWords = rawBuckets[i]
            val startUs = cueWords.first().startUs
            val endUs = cueWords.last().endUs
            val charSum = cueWords.sumOf { it.text.length + 1 }
            val hasNext = i < rawBuckets.lastIndex
            val isComplete = hasNext ||
                coveredUntilUs == Long.MAX_VALUE ||
                coveredUntilUs >= endUs + COMPLETE_MARGIN_US ||
                charSum >= 70 ||
                (endUs - startUs) >= 4_200_000L

            val recentForEcho = if (prevCueEndUs != Long.MIN_VALUE && startUs - prevCueEndUs in 0L..6_000_000L) {
                prevCueWords
            } else {
                emptyList()
            }
            val formattedResult = formatCueInternal(
                words = cueWords,
                startUs = startUs,
                endUs = endUs,
                censor = null, // keep SRT transcript uncensored; censor on display
                recentCueWords = recentForEcho,
            )
            val formatted = formattedResult.text
            if (formatted.isEmpty()) continue
            val builtCue = BuiltCue(startUs, endUs, cueWords, formatted, isComplete, isSnapped = formattedResult.isSnapped)
            newlyBuilt.add(builtCue)
            prevCueEndUs = endUs
            prevCueWords = formatted.lowercase().split(WHITESPACE_REGEX).map { normalizeWord(it) }.filter { it.isNotEmpty() }
            if (isComplete) {
                synchronized(transcriptLock) {
                    if (recordedCues.size < MAX_RECORDED_CUES) {
                        recordedCues[startUs / 400_000L] = RecordedCue(startUs, endUs, formatted)
                    }
                }
            }
        }

        val newlyCommitted = ArrayList<BuiltCue>()
        var prevBeforeNew: String? = null
        var commitEpoch = 0
        var playheadNow = Long.MIN_VALUE
        val combined = synchronized(buildLock) {
            prevBeforeNew = committedCues.lastOrNull()?.formattedRaw
            commitEpoch = sessionEpoch
            playheadNow = lastPlayheadUs
            for (c in newlyBuilt) {
                if (c.isComplete) {
                    if (committedCues.none { abs(it.startUs - c.startUs) <= 250_000L }) {
                        committedCues.add(c)
                        newlyCommitted.add(c)
                        if (committedCues.size > MAX_COMMITTED_WINDOW) committedCues.removeAt(0)
                    }
                    if (c.endUs > committedUntilUs) committedUntilUs = c.endUs
                }
            }
            val result = ArrayList<BuiltCue>(committedCues.size + 2)
            result.addAll(committedCues)
            for (c in newlyBuilt) {
                if (!c.isComplete) result.add(c)
            }
            cachedWordCount = words.size
            cachedFirstUs = firstUs
            cachedLastUs = lastUs
            cachedCoveredBucket = coveredBucket
            cachedRefVersion = refVer
            cachedCues = result
            result
        }
        // Enqueue newly committed future cues (30-50 s ahead of playback) for optional on-device
        // Apple Intelligence proofreading, skipping snapped human refs, two-speaker dashes, and past cues.
        if (newlyCommitted.isNotEmpty()) {
            var rollingPrev = prevBeforeNew
            for (c in newlyCommitted) {
                val alreadyPlayed = playheadNow != Long.MIN_VALUE && c.startUs <= playheadNow + LEAD_US
                val isTwoSpeaker = c.formattedRaw.startsWith("- ")
                if (!c.isSnapped && !isTwoSpeaker && !alreadyPlayed) {
                    val ctx = snapshotProofreadContext(c.startUs, c.endUs)
                    SiftAiProofreader.enqueue(
                        sessionEpoch = commitEpoch,
                        startUs = c.startUs,
                        endUs = c.endUs,
                        rawCue = c.formattedRaw,
                        previousCue = rollingPrev,
                        showTitle = DubtitleStatus.showTitle,
                        glossaryTerms = ctx.first,
                        alignedReferenceLines = ctx.second,
                    )
                }
                rollingPrev = c.formattedRaw
            }
        }
        return combined
    }

    /** Returns `(topGlossaryTerms, closestReferenceLine)` around `[startUs, endUs]` for the on-device LLM proofreader. */
    internal fun snapshotProofreadContext(startUs: Long, endUs: Long): Pair<List<String>, List<String>> = synchronized(refLock) {
        val adjStart = startUs - estimatedRefOffsetUs
        val adjEnd = endUs - estimatedRefOffsetUs
        val terms = LinkedHashSet<String>()
        var closestRefLine: String? = null
        var closestRefDist = Long.MAX_VALUE
        for (ref in referenceCues) {
            if (ref.startUs > adjEnd + 4_500_000L) break
            if (ref.endUs < adjStart - 4_500_000L) continue
            terms.addAll(ref.properNouns)
            val dist = abs(ref.startUs - adjStart)
            if (dist < closestRefDist) {
                closestRefDist = dist
                closestRefLine = ref.rawPlain.replace('\n', ' ').trim()
            }
        }
        terms.addAll(showGlossaryList.take(20))
        terms.addAll(globalProperList.take(15))
        terms.addAll(episodeJargon.take(20))
        val refs = if (!closestRefLine.isNullOrEmpty()) listOf(closestRefLine) else emptyList()
        terms.take(36) to refs
    }

    /**
     * Atomically applies an asynchronous on-device LLM proofread improvement to a future committed
     * cue + SRT transcript only when the session epoch, cue timing, and original text still match.
     */
    internal fun applyProofreadResult(
        epoch: Int,
        startUs: Long,
        endUs: Long,
        expectedOriginalFlat: String,
        improvedText: String,
    ): Boolean {
        val wrapped = if (improvedText.contains('\n')) improvedText else wrapBalancedTwoLines(improvedText)
        val applied = synchronized(buildLock) {
            if (epoch != sessionEpoch) return@synchronized false
            var matched = false
            for (idx in committedCues.indices) {
                val c = committedCues[idx]
                if (
                    abs(c.startUs - startUs) <= 250_000L &&
                    abs(c.endUs - endUs) <= 250_000L &&
                    c.formattedRaw.replace('\n', ' ').trim() == expectedOriginalFlat
                ) {
                    committedCues[idx] = c.copy(formattedRaw = wrapped)
                    matched = true
                    break
                }
            }
            if (!matched) return@synchronized false
            cachedCues = cachedCues.map { c ->
                if (
                    abs(c.startUs - startUs) <= 250_000L &&
                    abs(c.endUs - endUs) <= 250_000L &&
                    c.formattedRaw.replace('\n', ' ').trim() == expectedOriginalFlat
                ) {
                    c.copy(formattedRaw = wrapped)
                } else {
                    c
                }
            }
            true
        }
        if (!applied) return false
        synchronized(transcriptLock) {
            val key = startUs / 400_000L
            val existing = recordedCues[key]
            if (
                existing != null &&
                abs(existing.startUs - startUs) <= 450_000L &&
                existing.text.replace('\n', ' ').trim() == expectedOriginalFlat
            ) {
                recordedCues[key] = existing.copy(text = wrapped)
            }
        }
        return true
    }

    /**
     * Sorts, removes overlapping-window duplicate words, collapses ASR stutter loops
     * (DubTitlerr hallucination filter), and strips lone filler artifacts.
     */
    private fun sanitizeHeardWords(words: List<HeardWord>): List<HeardWord> {
        val sorted = if (isSortedByStart(words)) words else words.sortedBy { it.startUs }
        val out = ArrayList<HeardWord>(sorted.size)
        var repeatCount = 0
        var lastNorm = ""
        for (w in sorted) {
            val trimmed = w.text.trim()
            if (trimmed.isEmpty()) continue
            val norm = normalizeWord(trimmed)
            val prev = out.lastOrNull()
            if (prev != null && norm.isNotEmpty()) {
                // Overlapping 2 s window dedup: same word within 180 ms (ignoring punctuation like "time," vs "time").
                if (abs(w.startUs - prev.startUs) <= DEDUP_WORD_US && norm == lastNorm) {
                    continue
                }
                // Drop clipped prefix stutters right before the full word (e.g. "Kakai" + "Kakashi"),
                // while preserving genuine plural/possessive pairs ("Hokage Hokages", "Naruto Naruto's").
                val isInflectedNext = norm == "${lastNorm}s" ||
                    norm == "${lastNorm}es" ||
                    norm == "${lastNorm}'s" ||
                    norm == "${lastNorm}ed" ||
                    norm == "${lastNorm}ing"
                val isClippedPrefix = !norm.startsWith(lastNorm) || lastNorm.length * 10 <= norm.length * 7
                if (
                    lastNorm.length >= 4 &&
                    norm.length > lastNorm.length &&
                    !isInflectedNext &&
                    isClippedPrefix &&
                    w.startUs - prev.endUs <= 350_000L &&
                    norm.startsWith(lastNorm.take(4)) &&
                    !SiftSentenceRefiner.isCommonEnglishWord(lastNorm)
                ) {
                    out[out.lastIndex] = if (trimmed === w.text) w else HeardWord(w.startUs, w.endUs, trimmed, w.exactEdges)
                    lastNorm = norm
                    repeatCount = 0
                    continue
                }
                // Collapse unpunctuated ASR stutter repetitions ("the the", "rule rule"),
                // preserving natural punctuated dialogue ("Now, now", "There, there", "Sasuke, Sasuke").
                val prevEndedWithPunct = prev.text.lastOrNull()?.let { it in ",.?!…;:" } == true
                if (!prevEndedWithPunct && norm == lastNorm && w.startUs - prev.endUs <= 550_000L) {
                    repeatCount++
                    val maxAllowed = if (norm in ALLOWED_EMPHASIS_REPEATS) 3 else 1
                    if (repeatCount >= maxAllowed) continue
                } else {
                    repeatCount = 0
                }
            } else {
                repeatCount = 0
            }
            out.add(if (trimmed === w.text) w else HeardWord(w.startUs, w.endUs, trimmed, w.exactEdges))
            lastNorm = norm
            // Collapse 2-word ASR chunk-overlap phrase stutters (e.g. "the body the body" within 700 ms),
            // preserving the end timestamp so the next word doesn't split into a new cue across a fake gap.
            val n = out.size
            if (n >= 4 && out[n - 2].startUs - out[n - 3].endUs <= 700_000L) {
                val a0 = normalizeWord(out[n - 4].text)
                val a1 = normalizeWord(out[n - 3].text)
                val b0 = normalizeWord(out[n - 2].text)
                val b1 = normalizeWord(out[n - 1].text)
                if (a0 == b0 && a1 == b1 && a0.isNotEmpty() && a1.isNotEmpty() && a1 !in ALLOWED_EMPHASIS_REPEATS) {
                    val keptEnd = out[n - 1].endUs
                    val prevSecond = out[n - 3]
                    out[n - 3] = HeardWord(prevSecond.startUs, max(prevSecond.endUs, keptEnd), prevSecond.text, prevSecond.exactEdges)
                    out.removeAt(n - 1)
                    out.removeAt(n - 2)
                    lastNorm = a1
                }
            }
        }
        return out
    }

    private fun isSortedByStart(words: List<HeardWord>): Boolean {
        for (i in 1 until words.size) {
            if (words[i].startUs < words[i - 1].startUs) return false
        }
        return true
    }

    private fun hasNearbyTimestamp(sortedUs: List<Long>, targetUs: Long, toleranceUs: Long): Boolean {
        if (sortedUs.isEmpty()) return false
        val idx = sortedUs.binarySearch(targetUs).let { if (it >= 0) it else -it - 1 }
        if (idx < sortedUs.size && abs(sortedUs[idx] - targetUs) <= toleranceUs) return true
        if (idx > 0 && abs(sortedUs[idx - 1] - targetUs) <= toleranceUs) return true
        return false
    }

    /**
     * Estimates the timing offset (`heardUs - refUs`) between the English dub audio and the
     * reference subtitle track so translated subs shifted by intros/recaps align cleanly.
     */
    private fun maybeEstimateReferenceOffset(words: List<HeardWord>) {
        if (words.size < 14) return
        val refs = synchronized(refLock) {
            if (referenceCues.isEmpty() || words.size - lastOffsetSampleWords < 20) return
            lastOffsetSampleWords = words.size
            referenceCues
        }
        val diffs = ArrayList<Long>(32)
        val sample = if (words.size > 80) words.subList(words.size - 80, words.size) else words
        for (w in sample) {
            val norm = normalizeWord(w.text)
            if (norm.length < 4 || norm in COMMON_STOP_AND_SHORT) continue
            for (ref in refs) {
                if (ref.startUs > w.startUs + MAX_REF_OFFSET_US) break
                if (ref.endUs < w.startUs - MAX_REF_OFFSET_US) continue
                if (norm in ref.contentWordSet) {
                    val diff = w.startUs - ref.startUs
                    if (abs(diff) <= MAX_REF_OFFSET_US) diffs.add(diff)
                }
            }
        }
        if (diffs.size < 6) return
        // Cluster around the densest 1.2 s bucket (offset voting).
        diffs.sort()
        var bestCount = 0
        var bestCenter = 0L
        var left = 0
        for (right in diffs.indices) {
            while (diffs[right] - diffs[left] > 1_200_000L) left++
            val count = right - left + 1
            if (count > bestCount) {
                bestCount = count
                bestCenter = diffs[(left + right) / 2]
            }
        }
        if (bestCount >= 4) {
            synchronized(refLock) {
                if (abs(bestCenter - estimatedRefOffsetUs) >= 400_000L) {
                    estimatedRefOffsetUs = bestCenter
                    referenceVersion++
                }
            }
        }
    }

    /**
     * Formats a single spoken cue using reference snapping (for near-identical lines),
     * 1-word & 2-word glossary restoration, internal commas, multi-speaker dashes,
     * punctuation, inline SFX, and balanced 2-line wrapping.
     */
    internal fun formatCue(
        words: List<HeardWord>,
        startUs: Long,
        endUs: Long,
        censor: ((String) -> String)? = null,
    ): String = formatCueInternal(words, startUs, endUs, censor, emptyList()).text

    private fun formatCueInternal(
        words: List<HeardWord>,
        startUs: Long,
        endUs: Long,
        censor: ((String) -> String)? = null,
        recentCueWords: List<String> = emptyList(),
    ): FormattedCueResult {
        if (words.isEmpty()) return FormattedCueResult("", false)
        // Drop lone stray filler syllables ("uh", "um", "hm") and <420ms fight-grunt hallucinations
        // ("A.", "The.", "Us.", "Me.", "I.", "Oop.") when isolated.
        if (words.size == 1) {
            val w0 = normalizeWord(words[0].text)
            val durUs = endUs - startUs
            if (w0 in NOISE_FILLER_WORDS) return FormattedCueResult("", false)
            if (durUs < 420_000L && w0 in SHORT_GRUNT_HALLUCINATIONS) return FormattedCueResult("", false)
        }

        // Detect whether ASR already supplied native punctuation/truecasing (e.g. Parakeet TDT).
        val hasNativePunctuation = words.any { w ->
            val t = w.text.trimEnd()
            t.isNotEmpty() && t.last() in ",.?!…"
        }
        val hasNativeTruecase = words.any { w ->
            w.text.any { it.isLowerCase() } && w.text.any { it.isUpperCase() }
        }

        val spokenLower = words.map { normalizeWord(it.text) }.filter { it.isNotEmpty() }
        if (spokenLower.isEmpty()) return FormattedCueResult("", false)
        val spokenContent = spokenLower.filter { it.length >= 3 && it !in COMMON_STOP_AND_SHORT }
        val spokenContentSet = spokenContent.toSet()

        val refCtx = synchronized(refLock) {
            val adjStart = startUs - estimatedRefOffsetUs
            val adjEnd = endUs - estimatedRefOffsetUs
            val localNames = LinkedHashSet<String>()
            val localMulti = ArrayList<Pair<List<String>, String>>()
            val nearbyRefWords = HashSet<String>()
            var bestPunct: String? = null
            var bestPunctOverlap = -1
            var bestSnapRef: RefCue? = null
            var bestSnapScore = 0.0
            var bestTwoSpeaker = false
            var matchedInlineSfx: String? = null

            for (ref in referenceCues) {
                if (ref.startUs > adjEnd + NAME_WINDOW_US) break
                if (ref.endUs < adjStart - NAME_WINDOW_US) continue
                localNames.addAll(ref.properNouns)
                for (mw in ref.multiWordNames) {
                    val parts = mw.lowercase().split(' ').filter { it.isNotEmpty() }
                    if (parts.size == 2) localMulti.add(parts to mw)
                }

                if (ref.endUs >= adjStart - PUNCT_WINDOW_US && ref.startUs <= adjEnd + PUNCT_WINDOW_US) {
                    nearbyRefWords.addAll(ref.lowerWords)
                    val overlap = spokenLower.count { it in ref.lowerWords }
                    val overlapFrac = overlap.toDouble() / spokenLower.size.coerceAtLeast(1)
                    val punctAllowed = when (ref.endingPunct) {
                        null -> false
                        "?!" -> overlap >= 2 && overlapFrac >= 0.50
                        else -> overlap >= 1 || abs(ref.startUs - adjStart) <= 1_500_000L
                    }
                    if (punctAllowed && overlap > bestPunctOverlap) {
                        bestPunctOverlap = overlap
                        bestPunct = ref.endingPunct
                    }
                    if (ref.isTwoSpeaker && abs(ref.startUs - adjStart) <= SNAP_WINDOW_US) {
                        bestTwoSpeaker = true
                    }
                    if (ref.inlineSfx != null && matchedInlineSfx == null && abs(ref.startUs - adjStart) <= SNAP_WINDOW_US) {
                        matchedInlineSfx = ref.inlineSfx
                    }
                }

                // High-overlap reference snap candidate: within ±2.8 s after offset alignment.
                if (
                    spokenContentSet.size >= 3 &&
                    ref.contentWordSet.size >= 3 &&
                    ref.endUs >= adjStart - SNAP_WINDOW_US &&
                    ref.startUs <= adjEnd + SNAP_WINDOW_US
                ) {
                    val shared = spokenContentSet.count { it in ref.contentWordSet }
                    if (shared >= 3) {
                        val spokenRecall = shared.toDouble() / spokenContentSet.size
                        val refRecall = shared.toDouble() / ref.contentWordSet.size
                        val wordRatio = ref.lowerWords.size.toDouble() / spokenLower.size.coerceAtLeast(1)
                        if (spokenRecall >= 0.72 && refRecall >= 0.60 && wordRatio in 0.65..1.45) {
                            val timeDistPenalty = abs(ref.startUs - adjStart) / 10_000_000.0
                            val score = spokenRecall + refRecall - timeDistPenalty
                            if (score > bestSnapScore) {
                                bestSnapScore = score
                                bestSnapRef = ref
                            }
                        }
                    }
                }
            }
            val combinedGlobalMap = if (showGlossaryNouns.isEmpty()) globalProperNouns else globalProperNouns + showGlossaryNouns
            val combinedGlobalList = if (showGlossaryList.isEmpty()) globalProperList else (globalProperList + showGlossaryList).distinct()
            RefContext(
                localProper = localNames.toList(),
                showProper = showGlossaryList,
                localMultiWord = localMulti,
                globalMap = combinedGlobalMap,
                globalList = combinedGlobalList,
                globalMultiWord = globalMultiWordNames,
                learnedMap = learnedCorrections,
                nearbyRefWords = nearbyRefWords,
                jargon = episodeJargon,
                matchedPunct = bestPunct,
                snapRef = bestSnapRef,
                twoSpeaker = bestTwoSpeaker,
                inlineSfx = matchedInlineSfx,
            )
        }

        // If the reference subtitle already matches the spoken dub line closely, use its clean
        // human punctuation, casing, missing little words, and formatting directly!
        val snapped = refCtx.snapRef
        if (snapped != null) {
            val cleanRef = snapped.rawPlain.trim()
            if (cleanRef.isNotEmpty()) {
                val finalSnapped = if (censor != null) censor(cleanRef) else cleanRef
                val text = if (finalSnapped.contains('\n')) finalSnapped else wrapBalancedTwoLines(finalSnapped)
                return FormattedCueResult(text, isSnapped = true)
            }
        }

        val allMultiWord = if (refCtx.localMultiWord.isNotEmpty()) {
            refCtx.localMultiWord + refCtx.globalMultiWord
        } else {
            refCtx.globalMultiWord
        }

        val tokens = ArrayList<String>(words.size)
        val pauseBeforeToken = ArrayList<Long>(words.size)
        var i = 0
        while (i < words.size) {
            val raw = words[i].text.trim()
            if (raw.isEmpty()) {
                i++
                continue
            }
            val gapBefore = if (i > 0) words[i].startUs - words[i - 1].endUs else 0L
            // Preserve any native trailing punctuation from Parakeet TDT (e.g. "Killua," or "wait?")
            val trailingPunct = raw.takeLastWhile { it in ",.?!…;:" }
            val coreRaw = if (trailingPunct.isNotEmpty()) raw.dropLast(trailingPunct.length) else raw
            val lower = coreRaw.lowercase()
            if (lower.isEmpty()) {
                i++
                continue
            }

            // 0) Learned 2-word or 1-word correction from prior 90-100% dubtitle matches on this show.
            if (i + 1 < words.size && refCtx.learnedMap.isNotEmpty()) {
                val nextCore = words[i + 1].text.trim().trimEnd { it in ",.?!…;:" }
                val nextPunct = words[i + 1].text.trim().takeLastWhile { it in ",.?!…;:" }
                val twoKey = "$lower ${nextCore.lowercase()}"
                val learnedTwo = refCtx.learnedMap[twoKey]
                if (learnedTwo != null) {
                    tokens.add(learnedTwo + nextPunct)
                    pauseBeforeToken.add(gapBefore)
                    i += 2
                    continue
                }
            }
            val learnedOne = refCtx.learnedMap[lower]
            if (learnedOne != null) {
                tokens.add(learnedOne + trailingPunct)
                pauseBeforeToken.add(gapBefore)
                i++
                continue
            }

            // 1) Try 2-word phrase match (e.g. "leaf village" -> "Leaf Village") OR 2-word split
            //    of a single anime proper noun (e.g. "he soca" -> "Hisoka", "gen eye" -> "Gennai").
            if (i + 1 < words.size && trailingPunct.isEmpty()) {
                val nextRaw = words[i + 1].text.trim()
                val nextPunct = nextRaw.takeLastWhile { it in ",.?!…;:" }
                val nextLower = nextRaw.dropLast(nextPunct.length).lowercase()
                if (nextLower.isNotEmpty()) {
                    val multiMatch = allMultiWord.firstOrNull { (parts, _) ->
                        parts.size == 2 && parts[0] == lower && parts[1] == nextLower
                    }?.second
                    if (multiMatch != null) {
                        tokens.add(multiMatch + nextPunct)
                        pauseBeforeToken.add(gapBefore)
                        i += 2
                        continue
                    }
                    val merged = lower + nextLower
                    if (
                        merged.length >= 5 &&
                        lower !in COMMON_STOP_AND_SHORT &&
                        nextLower !in COMMON_STOP_AND_SHORT &&
                        (!SiftSentenceRefiner.isCommonEnglishWord(lower) || !SiftSentenceRefiner.isCommonEnglishWord(nextLower))
                    ) {
                        val mergedProper = findClosestProperNoun(
                            lower = merged,
                            candidates = if (refCtx.localProper.isNotEmpty()) refCtx.localProper + refCtx.showProper else refCtx.showProper,
                            allowShort = false,
                            allowPhonetic = true,
                        )
                        if (mergedProper != null) {
                            tokens.add(mergedProper + nextPunct)
                            pauseBeforeToken.add(gapBefore)
                            i += 2
                            continue
                        }
                    }
                }
            }

            // 2) Contraction & informal dub normalization (preserving native Parakeet truecasing when present).
            var token = CONTRACTIONS[lower] ?: if (lower == "i" || lower.startsWith("i'")) {
                "I" + lower.drop(1)
            } else if (hasNativeTruecase) {
                coreRaw
            } else {
                lower
            }

            // 3) Single-word proper noun restoration:
            //    - Exact matches apply to true proper nouns (never common English words).
            //    - Fuzzy/phonetic matches ONLY fire on NON-common words so Parakeet's accurate
            //      ordinary English ("got", "going", "amount", "matter", "slowly", "year") is
            //      NEVER overwritten by character names ("Gon", "Ging", "Aunt", "Master", "Silva").
            val isCommon = SiftSentenceRefiner.isCommonEnglishWord(lower)
            val exactLocal = if (!isCommon) refCtx.localProper.firstOrNull { it.equals(lower, ignoreCase = true) } else null
            val exactGlobal = if (!isCommon) refCtx.globalMap[lower] else null
            val prevLowerWord = tokens.lastOrNull()?.trimEnd(',', '.', '?', '!', '…')?.lowercase()
            val localHomophone = if (isCommon && refCtx.localProper.isNotEmpty() && prevLowerWord in NAME_CONTEXT_PRECEDERS) {
                refCtx.localProper.firstOrNull { cand ->
                    val cl = cand.lowercase()
                    cl.length >= 3 && (lower == cl + "e" || cl == lower + "e")
                }
            } else {
                null
            }
            if (exactLocal != null) {
                token = exactLocal
            } else if (localHomophone != null) {
                token = localHomophone
            } else if (exactGlobal != null) {
                token = exactGlobal
            } else if (!isCommon && lower.length >= 4 && lower !in COMMON_STOP_AND_SHORT) {
                val fuzzyLocal = findClosestProperNoun(lower, refCtx.localProper, allowShort = false, allowPhonetic = true)
                val fuzzyShow = if (fuzzyLocal == null) {
                    findClosestProperNoun(
                        lower = lower,
                        candidates = refCtx.showProper.filter { it.length >= 5 },
                        allowShort = false,
                        allowPhonetic = true,
                    )
                } else {
                    null
                }
                val fuzzyGlobal = if (fuzzyLocal == null && fuzzyShow == null && lower.length >= 5) {
                    findClosestProperNoun(lower, refCtx.globalList.filter { it.length >= 5 }, allowShort = false, allowPhonetic = false)
                } else {
                    null
                }
                if (fuzzyLocal != null) {
                    token = fuzzyLocal
                } else if (fuzzyShow != null) {
                    token = fuzzyShow
                } else if (fuzzyGlobal != null) {
                    token = fuzzyGlobal
                }
            }

            tokens.add(token + trailingPunct)
            pauseBeforeToken.add(gapBefore)
            i++
        }

        if (tokens.isEmpty()) return FormattedCueResult("", false)

        // Multi-speaker formatting when aligned with a 2-speaker reference cue & internal pause.
        if (refCtx.twoSpeaker && tokens.size >= 4) {
            var splitIdx = -1
            var maxPause = TWO_SPEAKER_PAUSE_US
            for (idx in 1 until tokens.lastIndex) {
                val p = pauseBeforeToken[idx]
                if (p >= maxPause) {
                    maxPause = p
                    splitIdx = idx
                }
            }
            if (splitIdx in 1 until tokens.size) {
                val firstPart = finalizeSentence(tokens.subList(0, splitIdx), null, censor)
                val secondPart = finalizeSentence(tokens.subList(splitIdx, tokens.size), refCtx.matchedPunct, censor)
                if (firstPart.isNotEmpty() && secondPart.isNotEmpty()) {
                    return FormattedCueResult("- $firstPart\n- $secondPart", isSnapped = false)
                }
            }
        }

        // Insert natural internal commas only when ASR did not already supply native punctuation.
        val punctuated = ArrayList<String>(tokens.size)
        for (idx in tokens.indices) {
            var t = tokens[idx]
            if (idx == 0) {
                t = t.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                if (!hasNativePunctuation && tokens.size >= 3 && t.lowercase() in COMMA_STARTERS && t.lastOrNull()?.let { it !in ",.?!…" } == true) {
                    t += ","
                }
            } else if (!hasNativePunctuation) {
                val pause = pauseBeforeToken[idx]
                if (pause >= COMMA_PAUSE_US && punctuated.isNotEmpty()) {
                    val prev = punctuated.last()
                    if (prev.lastOrNull()?.let { it !in ",.?!…" } == true && prev.lowercase() !in NO_COMMA_BEFORE_BREAK) {
                        punctuated[punctuated.lastIndex] = "$prev,"
                    }
                }
                if (idx == tokens.lastIndex && tokens.size >= 3 && t.lowercase() in TAG_QUESTIONS) {
                    val prev = punctuated.last()
                    if (prev.lastOrNull()?.let { it !in ",.?!…" } == true) {
                        punctuated[punctuated.lastIndex] = "$prev,"
                    }
                }
            }
            punctuated.add(t)
        }

        var joined = punctuated.joinToString(" ")
        val allowedProperLower = HashSet<String>(refCtx.globalMap.size + refCtx.localProper.size).apply {
            addAll(refCtx.globalMap.keys)
            refCtx.localProper.forEach { add(it.lowercase()) }
            for ((parts, phrase) in allMultiWord) {
                if (joined.contains(phrase)) addAll(parts)
            }
        }
        joined = SiftSentenceRefiner.refine(
            sentence = joined,
            allowedProperNounsLower = allowedProperLower,
            nearbyRefWords = refCtx.nearbyRefWords,
            episodeJargon = refCtx.jargon,
            recentCueWords = recentCueWords,
        )
        if (censor != null) joined = censor(joined)

        // Ending punctuation: aligned reference cue -> tag question -> question starter -> period.
        // Strip trailing comma/semicolon/colon first so we never emit "drops,." or "turtle,…"!
        val lastChar = joined.lastOrNull()
        if (lastChar != null && lastChar !in ".?!…") {
            if (lastChar in ",;:") {
                joined = joined.dropLast(1).trimEnd()
            }
            val cleanFirstLower = tokens.first().trimEnd(',', '.', '?', '!', '…').lowercase()
            val cleanLastLower = tokens.last().trimEnd(',', '.', '?', '!', '…').lowercase()
            val safeRefPunct = refCtx.matchedPunct?.takeUnless { p ->
                (p == "?!" || p == "!") && cleanLastLower in DANGLING_LINE_END_WORDS
            }
            val punct = when {
                safeRefPunct != null -> safeRefPunct
                cleanLastLower in TAG_QUESTIONS && tokens.size >= 2 -> "?"
                cleanFirstLower in QUESTION_STARTERS && tokens.size >= 2 -> "?"
                else -> "."
            }
            if (joined.isNotEmpty() && joined.last() !in ".?!…") {
                joined += punct
            }
        }

        // Prepend inline SDH sound effect (e.g. "[sighs]") if matched on this exact line.
        val sfx = refCtx.inlineSfx
        val wrapped = wrapBalancedTwoLines(joined)
        val finalText = if (sfx != null && !wrapped.contains(sfx) && !wrapped.contains('\n')) {
            "$sfx\n$wrapped"
        } else {
            wrapped
        }
        return FormattedCueResult(finalText, isSnapped = false)
    }

    private fun finalizeSentence(
        part: List<String>,
        punctHint: String?,
        censor: ((String) -> String)?,
    ): String {
        if (part.isEmpty()) return ""
        val copy = part.toMutableList()
        copy[0] = copy[0].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        var text = copy.joinToString(" ")
        if (censor != null) text = censor(text)
        val last = text.lastOrNull()
        if (last != null && last !in ".?!…") {
            if (last in ",;:") {
                text = text.dropLast(1).trimEnd()
            }
            val cleanFirst = copy.first().trimEnd(',', '.', '?', '!', '…', ';', ':').lowercase()
            val punct = when {
                punctHint != null -> punctHint
                cleanFirst in QUESTION_STARTERS && copy.size >= 2 -> "?"
                else -> "."
            }
            if (text.isNotEmpty() && text.last() !in ".?!…") {
                text += punct
            }
        }
        return text
    }

    private fun isStandaloneSfxOrSong(plain: String): Boolean {
        if (plain.contains('♪') || plain.contains('♫')) return true
        val trimmed = plain.trim()
        if (trimmed.length < 3 || trimmed.length > 64) return false
        return (trimmed.startsWith('[') && trimmed.endsWith(']')) ||
            (trimmed.startsWith('(') && trimmed.endsWith(')')) ||
            (trimmed.startsWith('*') && trimmed.endsWith('*'))
    }

    private fun isLikelyOnScreenSign(plain: String): Boolean {
        val trimmed = plain.trim()
        if (trimmed.startsWith("Sign:", ignoreCase = true) || trimmed.startsWith("Title:", ignoreCase = true)) {
            return true
        }
        if (trimmed.length !in 4..42) return false
        var letters = 0
        var uppers = 0
        for (c in trimmed) {
            if (c.isLetter()) {
                letters++
                if (c.isUpperCase()) uppers++
            }
        }
        return letters >= 4 && uppers == letters && !trimmed.endsWith('?')
    }

    private fun extractInlineSfx(plain: String): String? {
        val openBracket = plain.indexOf('[')
        if (openBracket >= 0) {
            val close = plain.indexOf(']', openBracket + 1)
            if (close > openBracket + 2 && close - openBracket <= 28) {
                return plain.substring(openBracket, close + 1)
            }
        }
        val openParen = plain.indexOf('(')
        if (openParen >= 0) {
            val close = plain.indexOf(')', openParen + 1)
            if (close > openParen + 2 && close - openParen <= 28) {
                return plain.substring(openParen, close + 1)
            }
        }
        return null
    }

    private fun normalizeWord(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (c in raw) {
            if (c.isLetterOrDigit() || c == '\'') sb.append(c.lowercaseChar())
        }
        return sb.toString()
    }

    /** Consonant skeleton for phonetic matching of anime names (e.g. "hisoka" -> "hsk", "killua" -> "kl"). */
    private fun phoneticSkeleton(lower: String): String {
        val sb = StringBuilder(lower.length)
        var prev = '\u0000'
        for (i in lower.indices) {
            val mapped = when (val c = lower[i]) {
                'c', 'q' -> 'k'
                'z' -> 's'
                'w' -> 'v'
                'y' -> if (i == 0) 'y' else continue
                'a', 'e', 'i', 'o', 'u', 'h' -> if (i == 0) c else continue
                else -> if (c.isLetter()) c else continue
            }
            if (mapped != prev) {
                sb.append(mapped)
                prev = mapped
            }
        }
        return sb.toString()
    }

    private fun wrapBalancedTwoLines(text: String): String {
        if (text.length <= MAX_LINE_CHARS) return text
        val mid = text.length / 2
        var bestSplit = -1
        var bestScore = Int.MAX_VALUE
        for (i in text.indices) {
            if (text[i] == ' ') {
                val left = i
                val right = text.length - i - 1
                if (left <= MAX_LINE_CHARS && right <= MAX_LINE_CHARS) {
                    var score = abs(i - mid)
                    // Prefer breaking right after a comma or sentence mark when close to center.
                    val prevChar = if (i > 0) text[i - 1] else ' '
                    if (prevChar in ",.?!…;:") score -= 6
                    if (score < bestScore) {
                        bestScore = score
                        bestSplit = i
                    }
                }
            }
        }
        if (bestSplit > 0) {
            return text.substring(0, bestSplit) + "\n" + text.substring(bestSplit + 1)
        }
        val split = text.lastIndexOf(' ', MAX_LINE_CHARS)
        return if (split > 0) {
            text.substring(0, split) + "\n" + text.substring(split + 1)
        } else {
            text
        }
    }

    private fun findClosestProperNoun(
        lower: String,
        candidates: List<String>,
        allowShort: Boolean,
        allowPhonetic: Boolean,
    ): String? {
        if (candidates.isEmpty()) return null
        val maxDist = when {
            lower.length >= 6 -> 2
            lower.length >= 4 -> 1
            allowShort && lower.length == 3 -> 1
            else -> return null
        }
        val lowerSkeleton = if (allowPhonetic && lower.length >= 4) phoneticSkeleton(lower) else ""
        val lowerCoarse = if (allowPhonetic && lower.length >= 5) SiftAiProofreader.coarsePhoneticSkeleton(lower) else ""
        var best: String? = null
        var bestDist = maxDist + 1
        for (cand in candidates) {
            val candLower = cand.lowercase()
            if (abs(candLower.length - lower.length) <= maxDist) {
                if (lower.length > 4 || candLower.firstOrNull() == lower.firstOrNull()) {
                    val d = levenshtein(lower, candLower, bestDist)
                    if (d < bestDist) {
                        bestDist = d
                        best = cand
                    }
                }
            }
            if (best == null && allowPhonetic && lowerSkeleton.length >= 2 && candLower.length >= 5) {
                val candSkel = phoneticSkeleton(candLower)
                val strongPrefix = lower.length >= 4 && candLower.startsWith(lower.take(2))
                val skelMatch = (lowerSkeleton.length >= 3 && candSkel == lowerSkeleton && abs(candLower.length - lower.length) <= 3) ||
                    (lowerSkeleton.length == 2 && candSkel == lowerSkeleton && strongPrefix && abs(candLower.length - lower.length) <= 2)
                if (skelMatch) {
                    best = cand
                    bestDist = maxDist
                } else if (
                    lowerCoarse.length >= 3 &&
                    candLower.firstOrNull() == lower.firstOrNull() &&
                    abs(candLower.length - lower.length) <= 2 &&
                    SiftAiProofreader.coarsePhoneticSkeleton(candLower) == lowerCoarse
                ) {
                    best = cand
                    bestDist = maxDist
                }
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

    private data class RefContext(
        val localProper: List<String>,
        val showProper: List<String>,
        val localMultiWord: List<Pair<List<String>, String>>,
        val globalMap: Map<String, String>,
        val globalList: List<String>,
        val globalMultiWord: List<Pair<List<String>, String>>,
        val learnedMap: Map<String, String>,
        val nearbyRefWords: Set<String>,
        val jargon: Set<String>,
        val matchedPunct: String?,
        val snapRef: RefCue?,
        val twoSpeaker: Boolean,
        val inlineSfx: String?,
    )

    private const val MAX_COMMITTED_WINDOW = 200

    private val WHITESPACE_REGEX = Regex("\\s+")

    private val NOISE_FILLER_WORDS = setOf("uh", "um", "hm", "hmm", "mm", "er")

    private val SHORT_GRUNT_HALLUCINATIONS = setOf(
        "a", "the", "an", "of", "to", "in", "at", "on", "us", "me", "i", "it",
        "have", "out", "oop", "up", "is", "be", "or", "by", "as",
    )

    private val ALLOWED_EMPHASIS_REPEATS = setOf(
        "no", "wait", "stop", "hey", "go", "run", "yes", "yeah", "ha", "oh",
        "now", "there", "well", "bye", "okay", "sorry", "please", "come", "hurry",
    )

    private val COMMA_STARTERS = setOf(
        "hey", "wait", "well", "look", "listen", "actually", "oh", "no", "yes", "yeah",
        "sorry", "please", "okay", "alright", "fine", "sure", "wow", "whoa", "man", "dude",
    )

    private val TAG_QUESTIONS = setOf("right", "huh", "eh", "okay")

    private val NO_COMMA_BEFORE_BREAK = setOf(
        "the", "a", "an", "to", "of", "in", "on", "at", "for", "with", "my", "your", "his", "her", "our", "their",
    )

    private val DANGLING_LINE_END_WORDS = setOf(
        "or", "and", "but", "the", "a", "an", "to", "of", "in", "on", "at", "for", "with", "if", "that", "is", "was",
    )

    private val NAME_CONTEXT_PRECEDERS = setOf(
        "for", "with", "hey", "hi", "yo", "mr", "mrs", "ms", "dr", "lord", "master", "captain", "sensei", "and", "ask", "tell", "find", "save", "help", "stop", "call",
    )

    private val CONTRACTIONS = mapOf(
        "im" to "I'm", "ive" to "I've", "ill" to "I'll", "id" to "I'd",
        "dont" to "don't", "cant" to "can't", "wont" to "won't", "didnt" to "didn't",
        "doesnt" to "doesn't", "isnt" to "isn't", "arent" to "aren't", "wasnt" to "wasn't",
        "werent" to "weren't", "wouldnt" to "wouldn't", "couldnt" to "couldn't", "shouldnt" to "shouldn't",
        "havent" to "haven't", "hasnt" to "hasn't", "hadnt" to "hadn't",
        "thats" to "that's", "whats" to "what's", "whos" to "who's", "wheres" to "where's",
        "whens" to "when's", "whys" to "why's", "hows" to "how's",
        "hes" to "he's", "shes" to "she's", "its" to "it's", "youre" to "you're",
        "theyre" to "they're", "weve" to "we've", "youve" to "you've", "theyve" to "they've",
        "theres" to "there's", "heres" to "here's", "lets" to "let's", "aint" to "ain't",
        "youll" to "you'll", "theyll" to "they'll", "youd" to "you'd", "theyd" to "they'd",
        "hed" to "he'd", "shed" to "she'd", "hell" to "he'll", "shell" to "she'll",
        "cmon" to "c'mon", "yall" to "y'all", "maam" to "ma'am", "oclock" to "o'clock",
    )

    private val QUESTION_STARTERS = setOf(
        "what", "what's", "where", "where's", "when", "when's", "why", "why's", "who", "who's", "how", "how's",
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

/** On-player formatted caption overlay when Auto-generated dubtitle is selected (transparent background). */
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
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = TextStyle(
                color = Color.White,
                fontSize = 19.sp,
                lineHeight = 24.sp,
                fontWeight = FontWeight.SemiBold,
                shadow = Shadow(color = Color.Black, offset = Offset(1.5f, 1.5f), blurRadius = 6f),
            ),
        )
    }
}
