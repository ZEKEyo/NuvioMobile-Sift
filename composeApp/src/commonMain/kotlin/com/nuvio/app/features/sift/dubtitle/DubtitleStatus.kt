package com.nuvio.app.features.sift.dubtitle

import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Nuvio Sift dubtitles: how well each English subtitle (by url) matches the words heard in the
 * playing audio. Filled by the dubtitle coordinator, read by the subtitle list.
 */
object DubtitleStatus {
    /** At or above this, a subtitle is labelled a dubtitle (it follows the dub's wording). */
    const val DUBTITLE_PERCENT = 60

    /** At or above this, with enough words heard, the player may switch to it on its own. */
    const val AUTO_SWITCH_PERCENT = 80

    /** Words heard before a score is trusted enough to stop sampling or switch. */
    const val CONFIDENT_WORDS = 40

    /** Points ahead of every other subtitle that make a match sure before [CONFIDENT_WORDS]. */
    const val CLEAR_LEAD = 20

    /** Words needed before a first, provisional score is shown. */
    const val FIRST_LOOK_WORDS = 12

    /** Words needed before a match may switch subtitles (80-100% locks immediately at 18 words, or 14 words at 92%+). */
    const val SWITCH_WORDS = 18

    /** Very high match threshold that locks conclusively even faster (e.g. 92-100% on 14+ distinct words). */
    const val INSTANT_LOCK_PERCENT = 92
    const val INSTANT_LOCK_WORDS = 14

    /** Scores of subtitle tracks inside the video file are keyed by this plus the track number. */
    const val EMBEDDED_PREFIX = "embedded:"

    /** The score key of a built-in track, from its player track id (e.g. "3" or "0:3"). */
    fun embeddedKey(trackId: String?): String? =
        trackId?.substringAfterLast(':')?.takeIf { it.isNotBlank() }?.let { EMBEDDED_PREFIX + it }

    @Volatile var enabled: Boolean = true
    @Volatile var autoSwitch: Boolean = true

    /**
     * Words Sift's profanity listener has already transcribed (media ms, text). Scored alongside
     * dubtitle sampling so speech recognition work is shared instead of done twice.
     */
    @Volatile var extraHeard: (() -> List<Pair<Long, String>>)? = null

    @Volatile var siftListening: Boolean = false

    /** The playing file's name and episode number, to try subtitles made for it first. */
    @Volatile var sourceName: String? = null
    @Volatile var showTitle: String? = null
    @Volatile var season: Int? = null
    @Volatile var episode: Int? = null
    @Volatile var contentType: String? = null
    @Volatile var parentMetaId: String? = null
    @Volatile var isAnimeContent: Boolean = false

    /** Stable key of the current episode/movie for [DubtitleMemory] persistence. */
    @Volatile var currentContentKey: String? = null

    /** Installed by PlayerScreenRuntime to apply a dubtitle auto-switch in UI state. */
    @Volatile var onAutoSwitchRequested: ((url: String, delayMs: Int, percent: Int) -> Unit)? = null

    /** Installed by the active dubtitle coordinator so manual picks stop auto-switching. */
    @Volatile var onUserManualPick: (() -> Unit)? = null

    /**
     * How likely a subtitle (by its name) was made for the playing file: its episode number, words
     * shared with the file name (release group, resolution, show name), and dub hints.
     */
    fun nameMatch(subtitleName: String): Int {
        val name = subtitleName.lowercase()
        var points = DubtitleScorer.nameBonus(name, sourceName)
        episode?.let { ep ->
            if (extractNumbers(name).any { it == ep }) points += 4
        }
        val source = sourceName?.lowercase()
        if (source != null) {
            val sourceTokens = extractAlphaNumTokens(source)
            points += extractAlphaNumTokens(name).count { it in sourceTokens }.coerceAtMost(5)
        }
        return points
    }

    private fun extractNumbers(s: String): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i < s.length) {
            if (s[i].isDigit()) {
                val start = i
                while (i < s.length && s[i].isDigit()) i++
                s.substring(start, i).toIntOrNull()?.let { out.add(it) }
            } else {
                i++
            }
        }
        return out
    }

    private fun extractAlphaNumTokens(s: String): Set<String> {
        val out = HashSet<String>()
        var i = 0
        while (i < s.length) {
            if (s[i] in 'a'..'z' || s[i] in '0'..'9') {
                val start = i
                while (i < s.length && (s[i] in 'a'..'z' || s[i] in '0'..'9')) i++
                if (i - start >= 3) out.add(s.substring(start, i))
            } else {
                i++
            }
        }
        return out
    }

    var hunting: Boolean
        get() {
            if (!huntingFlag) return false
            val setAt = huntingSetAt ?: return false
            val since = huntingSince ?: return false
            return setAt.elapsedNow() < HUNT_FRESH_MS.milliseconds &&
                since.elapsedNow() < HUNT_MAX_MS.milliseconds
        }
        set(value) {
            val now = TimeSource.Monotonic.markNow()
            if (value && !huntingFlag) huntingSince = now
            huntingFlag = value
            huntingSetAt = now
        }

    @Volatile private var huntingFlag = false
    @Volatile private var huntingSetAt: TimeMark? = null
    @Volatile private var huntingSince: TimeMark? = null

    private const val HUNT_FRESH_MS = 3_000L
    private const val HUNT_MAX_MS = 90_000L

    /** Live summary of how many subtitles in the episode list were checked vs skipped/failed. */
    data class Coverage(
        val checked: Int,
        val totalEnglish: Int,
        val duplicates: Int,
        val failed: Int,
        val totalAll: Int,
        val done: Boolean,
    )

    private val coverageState = MutableStateFlow<Coverage?>(null)
    val coverage: StateFlow<Coverage?> = coverageState.asStateFlow()

    fun publishCoverage(cov: Coverage?) {
        coverageState.value = cov
    }

    private val progressState = MutableStateFlow<String?>(null)
    /** One line for the subtitle list: what the dubtitle search is doing. */
    val progress: StateFlow<String?> = progressState.asStateFlow()

    fun publishProgress(text: String?) {
        progressState.value = text
    }

    private val state = MutableStateFlow<Map<String, DubtitleScorer.Score>>(emptyMap())
    val scores: StateFlow<Map<String, DubtitleScorer.Score>> = state.asStateFlow()

    fun publish(scores: Map<String, DubtitleScorer.Score>) {
        state.value = scores
    }

    /** The player's corner meter: how far the search is, or its result once [done]. */
    data class Meter(val fraction: Float, val text: String, val done: Boolean)

    private val meterState = MutableStateFlow<Meter?>(null)
    val meter: StateFlow<Meter?> = meterState.asStateFlow()

    /** Once a result is shown it stays (until the next video), so the meter never reappears. */
    fun publishMeter(next: Meter?) {
        val previous = meterState.value
        if (previous?.done == true && next != null && !next.done) return
        if (previous?.done == true && next?.done == true && previous.text == next.text) return
        meterState.value = next
    }

    fun clear() {
        meterState.value = null
        huntingFlag = false
        huntingSetAt = null
        huntingSince = null
        state.value = emptyMap()
        progressState.value = null
        coverageState.value = null
    }

    /** The url of the best-matching subtitle, if it counts as a dubtitle. */
    fun bestDubtitleUrl(scores: Map<String, DubtitleScorer.Score>): String? =
        scores.entries.filter { it.value.percent >= DUBTITLE_PERCENT }.maxByOrNull { it.value.percent }?.key
}
